package com.datagrail.consent.network

import com.datagrail.consent.models.ConsentException
import com.datagrail.consent.utils.ConsentLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlin.math.pow
import kotlin.random.Random

/**
 * HTTP methods supported by the network client
 */
enum class HTTPMethod(val value: String) {
    GET("GET"),
    POST("POST"),
    PUT("PUT"),
    DELETE("DELETE"),
}

/**
 * Network client for making HTTP requests with retry support
 */
class NetworkClient {
    /**
     * Make an HTTP request
     * @param url The URL to request
     * @param method The HTTP method
     * @param body Optional request body string
     * @param headers Optional HTTP headers
     * @return Response body as string
     * @throws ConsentException.HttpError if the server returns a non-2xx response
     * @throws ConsentException.NetworkError if the request fails in transport
     */
    suspend fun request(
        url: String,
        method: HTTPMethod = HTTPMethod.GET,
        body: String? = null,
        headers: Map<String, String>? = null,
    ): String =
        withContext(Dispatchers.IO) {
            ConsentLogger.d("Making ${method.value} request")
            try {
                val parsedUrl = URL(url)
                if (parsedUrl.protocol != "https") {
                    throw ConsentException.NetworkError("Only HTTPS connections are allowed")
                }

                val connection = parsedUrl.openConnection() as HttpURLConnection
                if (connection is HttpsURLConnection) {
                    connection.sslSocketFactory = DistrustedSpki.socketFactory
                }

                connection.requestMethod = method.value
                connection.connectTimeout = 30000
                connection.readTimeout = 30000

                // Set headers
                headers?.forEach { (key, value) ->
                    connection.setRequestProperty(key, value)
                }

                // Set default content type for POST/PUT
                if (body != null && connection.getRequestProperty("Content-Type") == null) {
                    connection.setRequestProperty("Content-Type", "application/json")
                }

                // Write body if present
                if (body != null) {
                    connection.doOutput = true
                    connection.outputStream.use { outputStream ->
                        outputStream.write(body.toByteArray(Charsets.UTF_8))
                    }
                }

                val responseCode = connection.responseCode
                ConsentLogger.d("Response code: $responseCode")

                if (responseCode !in 200..299) {
                    // Read error stream but do not log its contents
                    try {
                        connection.errorStream?.bufferedReader()?.use { it.readText() }
                    } catch (_: Exception) {
                    }
                    ConsentLogger.e("HTTP error $responseCode")
                    throw ConsentException.HttpError(responseCode)
                }

                val responseBody = connection.inputStream.bufferedReader().use { it.readText() }
                ConsentLogger.d("Response received successfully")
                responseBody
            } catch (e: ConsentException) {
                ConsentLogger.e("Request failed: ${e.javaClass.simpleName}")
                throw e
            } catch (e: IOException) {
                ConsentLogger.e("IO error during request")
                throw ConsentException.NetworkError(e.message ?: "Network error", e)
            } catch (e: Exception) {
                ConsentLogger.e("Unexpected error during request")
                throw ConsentException.NetworkError(e.message ?: "Unknown error", e)
            }
        }

    /**
     * Retry an operation with exponential backoff and jitter
     * @param maxAttempts Maximum number of retry attempts (default: 5)
     * @param baseDelayMs Base delay in milliseconds (default: 250)
     * @param shouldRetry Decides whether a failure is worth retrying; definite rejections should return false
     * @param operation The suspend operation to retry
     * @return The result of the operation
     * @throws The last error if all attempts fail
     */
    internal suspend fun <T> retryWithBackoff(
        maxAttempts: Int = 5,
        baseDelayMs: Long = 250,
        shouldRetry: (Exception) -> Boolean = { true },
        operation: suspend () -> T,
    ): T {
        var attempt = 1
        var lastException: Exception? = null

        while (attempt <= maxAttempts) {
            try {
                return operation()
            } catch (e: Exception) {
                lastException = e

                if (attempt >= maxAttempts || !shouldRetry(e)) {
                    throw e
                }

                val baseDelay = (baseDelayMs * 2.0.pow(attempt.toDouble())).toLong()
                val jitter = (baseDelay * Random.nextDouble(0.0, 0.25)).toLong()
                delay(baseDelay + jitter)
                attempt++
            }
        }

        throw lastException ?: ConsentException.NetworkError("Retry failed")
    }
}
