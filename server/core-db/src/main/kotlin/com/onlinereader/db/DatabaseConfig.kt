package com.onlinereader.db

enum class DbType {
    SQLITE,
    POSTGRES,
}

data class DatabaseConfig(
    val type: DbType = DbType.SQLITE,
    val sqlitePath: String = "data/online-reader.db",
    val postgresUrl: String = "jdbc:postgresql://localhost:5432/online_reader",
    val postgresUser: String = "reader",
    val postgresPassword: String = "",
    val maxPoolSize: Int = 8,
)
