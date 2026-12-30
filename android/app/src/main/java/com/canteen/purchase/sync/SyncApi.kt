package com.canteen.purchase.sync

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

class SyncApiException(
    message: String,
    val network: Boolean = false,
    val code: Int? = null
) : Exception(message)

data class HttpResult(val code: Int, val body: String) {
    fun json(): JSONObject? = try {
        if (body.isBlank()) null else JSONObject(body)
    } catch (_: Exception) {
        null
    }

    fun errorDetail(): String {
        val parsed = json()
        val detail = parsed?.opt("detail")
        if (detail is String && detail.isNotBlank()) return detail
        if (detail != null && detail != JSONObject.NULL) return detail.toString()
        return "HTTP $code"
    }
}

/** 仅用标准库 HttpURLConnection 的最小客户端，无第三方网络依赖。 */
class SyncApi(
    private val connectTimeoutMs: Int = 8000,
    private val readTimeoutMs: Int = 20000
) {
    private fun open(baseUrl: String, path: String, method: String, token: String?): HttpURLConnection {
        val url = URL(baseUrl.trimEnd('/') + path)
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = connectTimeoutMs
        conn.readTimeout = readTimeoutMs
        conn.useCaches = false
        if (!token.isNullOrBlank()) {
            conn.setRequestProperty("Authorization", "Bearer $token")
        }
        return conn
    }

    private fun readResponse(conn: HttpURLConnection): HttpResult {
        val code = try {
            conn.responseCode
        } catch (e: IOException) {
            conn.disconnect()
            throw SyncApiException("网络连接失败：${e.message ?: "请检查本机服务与网络"}", network = true)
        }
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val body = try {
            stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        } catch (e: IOException) {
            throw SyncApiException("读取服务器响应失败：${e.message}", network = true)
        } finally {
            conn.disconnect()
        }
        return HttpResult(code, body)
    }

    fun login(baseUrl: String, username: String, password: String): JSONObject {
        val payload = JSONObject().put("username", username).put("password", password)
        val result = postJson(baseUrl, null, "/api/v1/auth/login", payload)
        if (result.code != 200) {
            throw SyncApiException(result.errorDetail(), code = result.code)
        }
        return result.json() ?: throw SyncApiException("登录响应格式不正确")
    }

    fun logout(baseUrl: String, token: String) {
        try {
            val conn = open(baseUrl, "/api/v1/auth/logout", "POST", token)
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.doOutput = true
            conn.outputStream.use { it.write("{}".toByteArray(Charsets.UTF_8)) }
            readResponse(conn)
        } catch (_: Exception) {
            // 退出以本地清除会话为准，网络不可达时也不阻塞用户退出。
        }
    }

    fun getJson(baseUrl: String, token: String, path: String): HttpResult {
        val conn = open(baseUrl, path, "GET", token)
        try {
            conn.setRequestProperty("Accept", "application/json")
            return readResponse(conn)
        } catch (e: SyncApiException) {
            throw e
        } catch (e: IOException) {
            conn.disconnect()
            throw SyncApiException("网络连接失败：${e.message ?: "请求未送达"}", network = true)
        }
    }

    fun postJson(baseUrl: String, token: String?, path: String, payload: JSONObject): HttpResult {
        val conn = open(baseUrl, path, "POST", token)
        try {
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Accept", "application/json")
            conn.doOutput = true
            val bytes = payload.toString().toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(bytes) }
            return readResponse(conn)
        } catch (e: SyncApiException) {
            throw e
        } catch (e: IOException) {
            conn.disconnect()
            throw SyncApiException("网络连接失败：${e.message ?: "请求未送达"}", network = true)
        }
    }

    /**
     * R6-C4：批量拉取审核状态（游标分页 + 单号补漏）。
     * 服务端路由：POST /api/v1/review-states/batch；无变更时客户端不再逐单 GET /review。
     */
    fun reviewStatesBatch(
        baseUrl: String,
        token: String,
        orderNos: List<String>?,
        cursor: String?,
        limit: Int
    ): HttpResult {
        val payload = JSONObject()
        if (!orderNos.isNullOrEmpty()) payload.put("order_nos", JSONArray(orderNos))
        if (!cursor.isNullOrBlank()) payload.put("cursor", cursor)
        payload.put("limit", limit)
        return postJson(baseUrl, token, "/api/v1/review-states/batch", payload)
    }

    fun uploadPhoto(
        baseUrl: String,
        token: String,
        orderNo: String,
        fields: Map<String, String>,
        original: File,
        watermarked: File
    ): HttpResult {
        if (!original.isFile || !watermarked.isFile) {
            throw SyncApiException("本地照片文件缺失，无法上传")
        }
        val boundary = "----CanteenSync${UUID.randomUUID()}"
        val conn = open(baseUrl, "/api/v1/orders/$orderNo/photos", "POST", token)
        try {
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            conn.setRequestProperty("Accept", "application/json")
            conn.doOutput = true
            // 预先算出完整 multipart 的字节数并写 Content-Length，避免代理/服务端对分块请求体处理不一致。
            val textParts = fields.map { (key, value) ->
                ("--$boundary\r\n" +
                    "Content-Disposition: form-data; name=\"$key\"\r\n\r\n" +
                    value +
                    "\r\n").toByteArray(Charsets.UTF_8)
            }
            fun fileHeader(partName: String, file: File, contentType: String): ByteArray {
                val safeName = file.name.replace("\"", "_")
                return ("--$boundary\r\n" +
                    "Content-Disposition: form-data; name=\"$partName\"; filename=\"$safeName\"\r\n" +
                    "Content-Type: $contentType\r\n\r\n").toByteArray(Charsets.UTF_8)
            }
            val originalHeader = fileHeader("original", original, "image/jpeg")
            val watermarkedHeader = fileHeader("watermarked", watermarked, "image/jpeg")
            val crlf = "\r\n".toByteArray(Charsets.UTF_8)
            val closing = "--$boundary--\r\n".toByteArray(Charsets.UTF_8)
            val totalBytes = textParts.sumOf { it.size.toLong() } +
                originalHeader.size + original.length() + crlf.size +
                watermarkedHeader.size + watermarked.length() + crlf.size +
                closing.size
            conn.setFixedLengthStreamingMode(totalBytes)
            BufferedOutputStream(conn.outputStream).use { out ->
                for (part in textParts) out.write(part)
                out.write(originalHeader)
                original.inputStream().use { input -> input.copyTo(out) }
                out.write(crlf)
                out.write(watermarkedHeader)
                watermarked.inputStream().use { input -> input.copyTo(out) }
                out.write(crlf)
                out.write(closing)
                out.flush()
            }
            return readResponse(conn)
        } catch (e: SyncApiException) {
            throw e
        } catch (e: IOException) {
            conn.disconnect()
            throw SyncApiException("照片上传中断：${e.message ?: "网络异常"}", network = true)
        }
    }

    /**
     * R9 契约 v1 单图上传：只上送成品 JPEG，表单文件字段名固定为 `photo`；
     * 旧双图记录继续走 [uploadPhoto] 的 original/watermarked 分支，二者互不影响。
     */
    fun uploadPhotoV1(
        baseUrl: String,
        token: String,
        orderNo: String,
        fields: Map<String, String>,
        photo: File
    ): HttpResult {
        if (!photo.isFile) throw SyncApiException("本地成品照片缺失，无法上传")
        val boundary = "----CanteenSync${UUID.randomUUID()}"
        val conn = open(baseUrl, "/api/v1/orders/$orderNo/photos/v1", "POST", token)
        try {
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            conn.setRequestProperty("Accept", "application/json")
            conn.doOutput = true
            val textParts = fields.map { (key, value) ->
                ("--$boundary\r\n" +
                    "Content-Disposition: form-data; name=\"$key\"\r\n\r\n" +
                    value +
                    "\r\n").toByteArray(Charsets.UTF_8)
            }
            val safeName = photo.name.replace("\"", "_")
            val fileHeader = ("--$boundary\r\n" +
                "Content-Disposition: form-data; name=\"photo\"; filename=\"$safeName\"\r\n" +
                "Content-Type: image/jpeg\r\n\r\n").toByteArray(Charsets.UTF_8)
            val crlf = "\r\n".toByteArray(Charsets.UTF_8)
            val closing = "--$boundary--\r\n".toByteArray(Charsets.UTF_8)
            val totalBytes = textParts.sumOf { it.size.toLong() } +
                fileHeader.size + photo.length() + crlf.size + closing.size
            conn.setFixedLengthStreamingMode(totalBytes)
            BufferedOutputStream(conn.outputStream).use { out ->
                for (part in textParts) out.write(part)
                out.write(fileHeader)
                photo.inputStream().use { input -> input.copyTo(out) }
                out.write(crlf)
                out.write(closing)
                out.flush()
            }
            return readResponse(conn)
        } catch (e: SyncApiException) {
            throw e
        } catch (e: IOException) {
            conn.disconnect()
            throw SyncApiException("照片上传中断：${e.message ?: "网络异常"}", network = true)
        }
    }
}