package com.onlinereader.localbook

open class BookValidationException(message: String, cause: Throwable? = null) :
    IllegalArgumentException(message, cause)

class QuotaExceededException(
    val usedBytes: Long,
    val incomingBytes: Long,
    val maxQuotaBytes: Long,
    message: String = "Storage quota exceeded: used=$usedBytes, incoming=$incomingBytes, limit=$maxQuotaBytes",
) : BookValidationException(message)
