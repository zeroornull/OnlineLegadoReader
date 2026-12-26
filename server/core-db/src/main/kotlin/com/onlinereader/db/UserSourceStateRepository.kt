package com.onlinereader.db

import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.sql.Connection
import java.sql.Types

data class UserSourceState(
    val userId: Long,
    val sourceId: Long,
    val cookies: String? = null,
    val variablesJson: String? = null,
    val loginHeader: String? = null,
    val updatedAt: Long = 0L,
) {
    override fun toString(): String =
        "UserSourceState(userId=$userId, sourceId=$sourceId, " +
            "hasCookies=${cookies != null}, hasVariables=${variablesJson != null}, " +
            "hasLoginHeader=${loginHeader != null}, updatedAt=$updatedAt)"
}

data class UserSourceStateInput(
    val cookies: String? = null,
    val variablesJson: String? = null,
    val loginHeader: String? = null,
) {
    override fun toString(): String =
        "UserSourceStateInput(hasCookies=${cookies != null}, " +
            "hasVariables=${variablesJson != null}, hasLoginHeader=${loginHeader != null})"
}

/**
 * Per-user encrypted storage for mutable book-source auth state (cookies, login headers,
 * and source variables), strictly scoped by `(userId, sourceId)` with AEAD AAD binding
 * (`userId:sourceId:field`).
 *
 * Fails closed with [SecretKeyConfigurationException] when [cipher] is `null` rather than
 * persisting plaintext secrets.
 */
class UserSourceStateRepository(
    private val database: Database,
    private val cipher: SecretCipher? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    val isEncryptionConfigured: Boolean
        get() = cipher != null

    fun get(userId: Long, sourceId: Long): UserSourceState? {
        val activeCipher = requireCipher()
        val row = transaction(database) {
            UserSourceStateTable
                .selectAll()
                .where { (UserSourceStateTable.userId eq userId) and (UserSourceStateTable.sourceId eq sourceId) }
                .singleOrNull()
        } ?: return null

        val cookies = row[UserSourceStateTable.cookiesEnc]?.let {
            activeCipher.decrypt(it, SecretCipher.buildStateAad(userId, sourceId, FIELD_COOKIES))
        }
        val loginHeader = row[UserSourceStateTable.loginHeaderEnc]?.let {
            activeCipher.decrypt(it, SecretCipher.buildStateAad(userId, sourceId, FIELD_LOGIN_HEADER))
        }
        val variables = row[UserSourceStateTable.variablesEnc]?.let {
            activeCipher.decrypt(it, SecretCipher.buildStateAad(userId, sourceId, FIELD_VARIABLES))
        } ?: row[UserSourceStateTable.variablesJson]

        return UserSourceState(
            userId = userId,
            sourceId = sourceId,
            cookies = cookies,
            variablesJson = variables,
            loginHeader = loginHeader,
            updatedAt = row[UserSourceStateTable.updatedAt],
        )
    }

    fun upsert(userId: Long, sourceId: Long, state: UserSourceStateInput): UserSourceState {
        val activeCipher = requireCipher()
        val now = clock()
        val cookiesEnc = state.cookies?.let {
            activeCipher.encrypt(it, SecretCipher.buildStateAad(userId, sourceId, FIELD_COOKIES))
        }
        val variablesEnc = state.variablesJson?.let {
            activeCipher.encrypt(it, SecretCipher.buildStateAad(userId, sourceId, FIELD_VARIABLES))
        }
        val loginHeaderEnc = state.loginHeader?.let {
            activeCipher.encrypt(it, SecretCipher.buildStateAad(userId, sourceId, FIELD_LOGIN_HEADER))
        }

        transaction(database) {
            val conn = connection.connection as Connection
            conn.prepareStatement(UPSERT_SQL).use { ps ->
                ps.setLong(1, userId)
                ps.setLong(2, sourceId)
                setNullableText(ps, 3, cookiesEnc)
                // Always clear legacy plaintext variables_json when writing through the encrypted repo.
                ps.setNull(4, Types.VARCHAR)
                setNullableText(ps, 5, variablesEnc)
                setNullableText(ps, 6, loginHeaderEnc)
                ps.setLong(7, now)
                ps.executeUpdate()
            }
        }

        return UserSourceState(
            userId = userId,
            sourceId = sourceId,
            cookies = state.cookies,
            variablesJson = state.variablesJson,
            loginHeader = state.loginHeader,
            updatedAt = now,
        )
    }

    fun delete(userId: Long, sourceId: Long): Boolean =
        transaction(database) {
            UserSourceStateTable.deleteWhere {
                (UserSourceStateTable.userId eq userId) and (UserSourceStateTable.sourceId eq sourceId)
            } > 0
        }

    fun deleteAllForUser(userId: Long): Int =
        transaction(database) {
            UserSourceStateTable.deleteWhere { UserSourceStateTable.userId eq userId }
        }

    fun deleteAllForSource(sourceId: Long): Int =
        transaction(database) {
            UserSourceStateTable.deleteWhere { UserSourceStateTable.sourceId eq sourceId }
        }

    internal fun encryptVariables(userId: Long, sourceId: Long, variablesJson: String): String =
        requireCipher().encrypt(
            variablesJson,
            SecretCipher.buildStateAad(userId, sourceId, FIELD_VARIABLES),
        )

    private fun requireCipher(): SecretCipher =
        cipher ?: throw SecretKeyConfigurationException(
            "${SecretCipher.ENV_VAR_NAME} is not configured; cannot access encrypted user source state.",
        )

    private fun setNullableText(ps: java.sql.PreparedStatement, index: Int, value: String?) {
        if (value == null) {
            ps.setNull(index, Types.VARCHAR)
        } else {
            ps.setString(index, value)
        }
    }

    companion object {
        const val FIELD_COOKIES: String = "cookies"
        const val FIELD_VARIABLES: String = "variables"
        const val FIELD_LOGIN_HEADER: String = "login_header"

        private val UPSERT_SQL: String =
            """
            INSERT INTO user_source_state (
                user_id,
                source_id,
                cookies_enc,
                variables_json,
                variables_enc,
                login_header_enc,
                updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (user_id, source_id) DO UPDATE SET
                cookies_enc = excluded.cookies_enc,
                variables_json = excluded.variables_json,
                variables_enc = excluded.variables_enc,
                login_header_enc = excluded.login_header_enc,
                updated_at = excluded.updated_at
            """.trimIndent()
    }
}
