package com.example.campus_inspection

import android.content.Context
import androidx.datastore.preferences.core.*
import androidx.work.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.*
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

val SYNC_ERROR = stringPreferencesKey("sync_error")
val SYNC_TIME = longPreferencesKey("sync_time")
const val SYNC = "campus_sync"

class CampusApi(private val root: String) {
    @Volatile private var current: HttpURLConnection? = null
    fun cancel() { current?.disconnect() }

    private class HttpError(val status: Int) : IllegalStateException("服务器响应 $status")

    private fun request(path: String, body: ByteArray? = null, type: String = "application/json"): ByteArray {
        val http = URL(root + path).openConnection() as HttpURLConnection
        current = http
        try {
            http.connectTimeout = 4500
            http.readTimeout = 12000
            http.instanceFollowRedirects = false
            if (body != null) {
                http.requestMethod = "POST"
                http.doOutput = true
                http.setRequestProperty("Content-Type", type)
                http.setFixedLengthStreamingMode(body.size)
                http.outputStream.use { it.write(body) }
            }
            val code = http.responseCode
            if (code !in 200..299) throw HttpError(code)
            return http.inputStream.use { it.readBytes() }
        } finally {
            http.disconnect()
            current = null
        }
    }

    fun json(path: String, post: JSONObject? = null) =
        JSONObject(String(request(path, post?.toString()?.toByteArray()), Charsets.UTF_8))

    fun tasks(room: String): List<Device> {
        val j = json("/api/tasks?room=" + URLEncoder.encode(room, "UTF-8"))
        check(j.getString("room") == room)
        return devices(room, j.getJSONArray("tasks"))
    }

    fun catalog(): Map<String, List<Device>> {
        val rooms = try {
            json("/api/catalog").getJSONObject("rooms")
        } catch (e: HttpError) {
            // 旧版课程后端仅支持按教室查询，全部成功后再统一写入。
            if (e.status != HttpURLConnection.HTTP_NOT_FOUND) throw e
            return presetRooms.keys.associateWith(::tasks)
        }
        return rooms.keys().asSequence().associateWith { room -> devices(room, rooms.getJSONArray(room)) }
    }

    private fun devices(room: String, tasks: JSONArray) = List(tasks.length()) { i ->
        val item = tasks.getJSONObject(i)
        Device(item.get("id") as String, room, item.get("deviceName") as String, item.get("location") as String)
    }

    fun upload(id: String, file: File) {
        val boundary = uuid()
        val head = "--$boundary\r\nContent-Disposition: form-data; name=\"photoId\"\r\n\r\n$id\r\n" +
            "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$id.jpg\"\r\n" +
            "Content-Type: image/jpeg\r\n\r\n"
        val body = head.toByteArray() + file.readBytes() + "\r\n--$boundary--\r\n".toByteArray()
        val response = request("/api/photos", body, "multipart/form-data; boundary=$boundary")
        check(JSONObject(String(response)).getString("photoId") == id)
    }

    fun download(context: Context, row: Inspection) {
        for (id in row.allPhotos()) {
            val dest = context.photo(id)
            if (dest.exists()) continue
            val bytes = request("/uploads/$id.jpg")
            check(bytes.size > 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte())
            val tmp = File(dest.parentFile, "$id.tmp")
            tmp.writeBytes(bytes)
            check(tmp.renameTo(dest))
        }
    }
}

fun schedule(context: Context, force: Boolean = false) {
    val job = OneTimeWorkRequestBuilder<SyncWorker>()
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS).build()
    WorkManager.getInstance(context).enqueueUniqueWork(SYNC,
        if (force) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE, job)
}

class SyncWorker(private val app: Context, params: WorkerParameters) : CoroutineWorker(app, params) {
    private val dao = InspectionDatabase.get(app).dao()
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val root = app.settings.data.first()[SERVER] ?: DEFAULT_SERVER
        val api = CampusApi(root)
        try {
            val queue = dao.queue().first().filter { it.conflict.isEmpty() }
            for (op in queue) {
                ensureActive()
                val row = Inspection.read(JSONObject(op.payload))
                for (id in row.allPhotos()) api.upload(id, app.photo(id))
                val entry = JSONObject().put("operationId", op.operationId).put("payload", row.json())
                val result = api.json("/api/sync/push", JSONObject().put("operations", JSONArray().put(entry)))
                val conflicts = result.getJSONArray("conflicts")
                if (conflicts.length() > 0) {
                    val other = Inspection.read(conflicts.getJSONObject(0))
                    api.download(app, other)
                    dao.merge(other)
                } else {
                    check(op.operationId in (result.getJSONArray("accepted").strings() +
                        result.getJSONArray("duplicated").strings()))
                    dao.ack(op.operationId)
                }
            }
            var cursor = dao.cursor(root) ?: 0
            do {
                ensureActive()
                val result = api.json("/api/sync/pull?cursor=$cursor")
                val records = result.getJSONArray("records")
                for (i in 0 until records.length()) {
                    val row = Inspection.read(records.getJSONObject(i))
                    api.download(app, row)
                    dao.merge(row)
                }
                cursor = result.getLong("cursor")
                dao.advance(CursorState(root, cursor))
            } while (records.length() == 50)
            app.settings.edit { it.remove(SYNC_ERROR); it[SYNC_TIME] = now() }
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            app.settings.edit { it[SYNC_ERROR] = when (e) {
                is SecurityException -> "请允许访问本地网络"
                is IllegalStateException -> e.message ?: "同步未完成"
                else -> "连接失败，请检查服务地址与网络"
            } }
            Result.retry()
        }
    }
}
