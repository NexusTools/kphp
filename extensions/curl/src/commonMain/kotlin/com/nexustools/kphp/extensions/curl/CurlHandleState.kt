package com.nexustools.kphp.extensions.curl

import com.nexustools.kphp.runtime.PhpValue

/**
 * Mutable state backing a PHP `CurlHandle` instance.
 */
class CurlHandleState {
    var url: String = ""
    val options: LinkedHashMap<Int, PhpValue> = LinkedHashMap()
    val cookies: LinkedHashMap<String, String> = LinkedHashMap()

    var returnTransfer: Boolean = false
    var includeHeader: Boolean = false
    var nobody: Boolean = false
    var isPost: Boolean = false
    var postFields: ByteArray? = null
    var customRequest: String? = null
    val requestHeaders: MutableList<String> = mutableListOf()
    var followLocation: Boolean = false
    var maxRedirs: Int = 20
    var timeoutMs: Long = 30_000L
    var connectTimeoutMs: Long = 10_000L
    var userAgent: String? = null
    var referer: String? = null
    var cookieHeader: String? = null
    var userPwd: String? = null
    var encoding: String? = null
    var sslVerifyPeer: Boolean = true
    var sslVerifyHost: Int = 2
    var headerFunction: PhpValue? = null
    var writeFunction: PhpValue? = null
    var closed: Boolean = false

    // Last execution metrics
    var lastStatusCode: Int = 0
    var lastEffectiveUrl: String = ""
    var lastContentType: String? = null
    var lastHeaderSize: Int = 0
    var lastDownloadSize: Long = 0L
    var lastTotalTimeSec: Double = 0.0
    var lastRedirectCount: Int = 0
    var lastErrno: Int = 0
    var lastError: String = ""
    var lastResponseContent: ByteArray? = null

    fun reset() {
        url = ""
        options.clear()
        returnTransfer = false
        includeHeader = false
        nobody = false
        isPost = false
        postFields = null
        customRequest = null
        requestHeaders.clear()
        followLocation = false
        maxRedirs = 20
        timeoutMs = 30_000L
        connectTimeoutMs = 10_000L
        userAgent = null
        referer = null
        cookieHeader = null
        userPwd = null
        encoding = null
        sslVerifyPeer = true
        sslVerifyHost = 2
        headerFunction = null
        writeFunction = null
        lastStatusCode = 0
        lastEffectiveUrl = ""
        lastContentType = null
        lastHeaderSize = 0
        lastDownloadSize = 0L
        lastTotalTimeSec = 0.0
        lastRedirectCount = 0
        lastErrno = 0
        lastError = ""
        lastResponseContent = null
    }

    fun copyFrom(other: CurlHandleState) {
        url = other.url
        options.clear()
        options.putAll(other.options)
        cookies.clear()
        cookies.putAll(other.cookies)
        returnTransfer = other.returnTransfer
        includeHeader = other.includeHeader
        nobody = other.nobody
        isPost = other.isPost
        postFields = other.postFields?.copyOf()
        customRequest = other.customRequest
        requestHeaders.clear()
        requestHeaders.addAll(other.requestHeaders)
        followLocation = other.followLocation
        maxRedirs = other.maxRedirs
        timeoutMs = other.timeoutMs
        connectTimeoutMs = other.connectTimeoutMs
        userAgent = other.userAgent
        referer = other.referer
        cookieHeader = other.cookieHeader
        userPwd = other.userPwd
        encoding = other.encoding
        sslVerifyPeer = other.sslVerifyPeer
        sslVerifyHost = other.sslVerifyHost
        headerFunction = other.headerFunction
        writeFunction = other.writeFunction
    }
}
