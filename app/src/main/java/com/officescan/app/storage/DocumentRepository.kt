package com.officescan.app.storage

import android.content.Context
import android.util.Log
import com.officescan.app.model.DocumentCorners
import com.officescan.app.model.FilterMode
import com.officescan.app.model.MarkupStroke
import com.officescan.app.model.MarkupType
import com.officescan.app.model.NormalizedPoint
import com.officescan.app.model.ScanDocument
import com.officescan.app.model.ScanPage
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 轻量本地项目仓库：将所有扫描项目、页面及手写批注/马赛克轨迹持久化为 JSON，重启 App 不丢失。
 * 所有磁盘读写均通过内部互斥锁串行化，杜绝并发写入临时文件冲突。
 */
object DocumentRepository {

    private const val TAG = "DocumentRepository"
    private const val FILE_NAME = "scan_documents.json"
    private val ioLock = Any()

    private fun storeFile(context: Context): File = File(context.filesDir, FILE_NAME)

    fun loadDocuments(context: Context): List<ScanDocument> {
        synchronized(ioLock) {
            val file = storeFile(context)
            if (!file.exists()) return emptyList()
            return try {
                val jsonText = file.readText(Charsets.UTF_8)
                val scansRoot = File(context.filesDir, "scans").canonicalPath
                deserializeDocumentsFromJson(
                    jsonText = jsonText,
                    pageFileValidator = { origPath, procPath ->
                        val procExists = File(procPath).exists()
                        if (!procExists && origPath.isNotBlank()) {
                            // 清理因异常中断遗留的孤立原图文件
                            runCatching {
                                val origFile = File(origPath)
                                if (origFile.exists() && origFile.canonicalPath.startsWith(scansRoot)) {
                                    origFile.delete()
                                }
                            }
                        }
                        procExists
                    }
                )
            } catch (t: Throwable) {
                Log.e(TAG, "读取扫描项目索引失败", t)
                emptyList()
            }
        }
    }

    fun saveDocuments(context: Context, documents: List<ScanDocument>) {
        synchronized(ioLock) {
            try {
                val jsonText = serializeDocumentsToJson(documents)
                val target = storeFile(context)
                val tmp = File(context.filesDir, "$FILE_NAME.tmp")
                tmp.writeText(jsonText, Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    val replaced = target.exists() && target.delete() && tmp.renameTo(target)
                    if (!replaced) {
                        target.writeText(jsonText, Charsets.UTF_8)
                        tmp.delete()
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "保存扫描项目索引失败", t)
            }
        }
    }

    internal fun serializeDocumentsToJson(documents: List<ScanDocument>): String {
        val root = JSONArray()
        documents.forEach { doc ->
            val docObj = JSONObject().apply {
                put("id", doc.id)
                put("title", doc.title)
                put("createdAt", doc.createdAt)
                put("updatedAt", doc.updatedAt)
                val pagesArr = JSONArray()
                doc.pages.forEach { page ->
                    pagesArr.put(
                        JSONObject().apply {
                            put("id", page.id)
                            put("originalPath", page.originalPath)
                            put("processedPath", page.processedPath)
                            put("corners", encodeCorners(page.corners))
                            put("filterMode", page.filterMode.name)
                            put("rotationDegrees", page.rotationDegrees)
                            put("markups", encodeMarkups(page.markups))
                            put("version", page.version)
                        }
                    )
                }
                put("pages", pagesArr)
            }
            root.put(docObj)
        }
        return root.toString()
    }

    internal fun deserializeDocumentsFromJson(
        jsonText: String,
        pageFileValidator: (origPath: String, procPath: String) -> Boolean = { _, _ -> true }
    ): List<ScanDocument> {
        if (jsonText.isBlank()) return emptyList()
        val root = JSONArray(jsonText)
        val result = ArrayList<ScanDocument>(root.length())
        for (i in 0 until root.length()) {
            val obj = root.getJSONObject(i)
            val pagesArr = obj.optJSONArray("pages") ?: JSONArray()
            val pages = ArrayList<ScanPage>(pagesArr.length())
            for (j in 0 until pagesArr.length()) {
                val pObj = pagesArr.getJSONObject(j)
                val origPath = pObj.optString("originalPath")
                val procPath = pObj.optString("processedPath")
                if (origPath.isNotBlank() && procPath.isNotBlank() && pageFileValidator(origPath, procPath)) {
                    pages.add(
                        ScanPage(
                            id = pObj.getString("id"),
                            originalPath = origPath,
                            processedPath = procPath,
                            corners = parseCorners(pObj.optJSONObject("corners")),
                            filterMode = runCatching {
                                FilterMode.valueOf(pObj.optString("filterMode", FilterMode.COLOR_ENHANCED.name))
                            }.getOrDefault(FilterMode.COLOR_ENHANCED),
                            rotationDegrees = pObj.optInt("rotationDegrees", 0),
                            markups = parseMarkups(pObj.optJSONArray("markups")),
                            version = pObj.optLong("version", System.currentTimeMillis())
                        )
                    )
                }
            }
            if (pages.isNotEmpty()) {
                result.add(
                    ScanDocument(
                        id = obj.getString("id"),
                        title = obj.optString("title", "未命名文档"),
                        createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                        updatedAt = obj.optLong("updatedAt", System.currentTimeMillis()),
                        pages = pages
                    )
                )
            }
        }
        return result.sortedByDescending { it.updatedAt }
    }

    private fun encodeCorners(corners: DocumentCorners): JSONObject {
        return JSONObject().apply {
            put("tlx", corners.topLeft.x.toDouble())
            put("tly", corners.topLeft.y.toDouble())
            put("trx", corners.topRight.x.toDouble())
            put("try", corners.topRight.y.toDouble())
            put("brx", corners.bottomRight.x.toDouble())
            put("bry", corners.bottomRight.y.toDouble())
            put("blx", corners.bottomLeft.x.toDouble())
            put("bly", corners.bottomLeft.y.toDouble())
        }
    }

    private fun parseCorners(obj: JSONObject?): DocumentCorners {
        if (obj == null) return DocumentCorners.DEFAULT_INSET
        return DocumentCorners(
            topLeft = NormalizedPoint(
                obj.optDouble("tlx", 0.08).toFloat(),
                obj.optDouble("tly", 0.08).toFloat()
            ),
            topRight = NormalizedPoint(
                obj.optDouble("trx", 0.92).toFloat(),
                obj.optDouble("try", 0.08).toFloat()
            ),
            bottomRight = NormalizedPoint(
                obj.optDouble("brx", 0.92).toFloat(),
                obj.optDouble("bry", 0.92).toFloat()
            ),
            bottomLeft = NormalizedPoint(
                obj.optDouble("blx", 0.08).toFloat(),
                obj.optDouble("bly", 0.92).toFloat()
            )
        )
    }

    private fun encodeMarkups(markups: List<MarkupStroke>): JSONArray {
        val arr = JSONArray()
        markups.forEach { stroke ->
            val pts = JSONArray()
            stroke.points.forEach { p ->
                pts.put(p.x.toDouble())
                pts.put(p.y.toDouble())
            }
            arr.put(
                JSONObject().apply {
                    put("type", stroke.type.name)
                    put("color", stroke.colorArgb)
                    put("width", stroke.widthFraction.toDouble())
                    put("pts", pts)
                }
            )
        }
        return arr
    }

    private fun parseMarkups(arr: JSONArray?): List<MarkupStroke> {
        if (arr == null || arr.length() == 0) return emptyList()
        val list = ArrayList<MarkupStroke>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val type = runCatching {
                MarkupType.valueOf(obj.optString("type", MarkupType.PEN.name))
            }.getOrDefault(MarkupType.PEN)
            val color = obj.optInt("color", 0xFFE53935.toInt())
            val width = obj.optDouble("width", 0.008).toFloat()
            val ptsArr = obj.optJSONArray("pts") ?: continue
            val pts = ArrayList<NormalizedPoint>(ptsArr.length() / 2)
            var idx = 0
            while (idx + 1 < ptsArr.length()) {
                pts.add(
                    NormalizedPoint(
                        x = ptsArr.optDouble(idx, 0.0).toFloat(),
                        y = ptsArr.optDouble(idx + 1, 0.0).toFloat()
                    )
                )
                idx += 2
            }
            if (pts.isNotEmpty()) {
                list.add(MarkupStroke(type, color, width, pts))
            }
        }
        return list
    }
}
