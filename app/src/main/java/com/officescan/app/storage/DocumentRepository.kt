package com.officescan.app.storage

import android.content.Context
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
 */
object DocumentRepository {

    private const val FILE_NAME = "scan_documents.json"

    private fun storeFile(context: Context): File = File(context.filesDir, FILE_NAME)

    fun loadDocuments(context: Context): List<ScanDocument> {
        val file = storeFile(context)
        if (!file.exists()) return emptyList()
        return runCatching {
            val root = JSONArray(file.readText(Charsets.UTF_8))
            val result = ArrayList<ScanDocument>(root.length())
            for (i in 0 until root.length()) {
                val obj = root.getJSONObject(i)
                val pagesArr = obj.optJSONArray("pages") ?: JSONArray()
                val pages = ArrayList<ScanPage>(pagesArr.length())
                for (j in 0 until pagesArr.length()) {
                    val pObj = pagesArr.getJSONObject(j)
                    val origPath = pObj.optString("originalPath")
                    val procPath = pObj.optString("processedPath")
                    if (origPath.isNotBlank() && procPath.isNotBlank() && File(procPath).exists()) {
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
            result.sortedByDescending { it.updatedAt }
        }.getOrDefault(emptyList())
    }

    fun saveDocuments(context: Context, documents: List<ScanDocument>) {
        runCatching {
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
            val target = storeFile(context)
            val tmp = File(context.filesDir, "$FILE_NAME.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(root.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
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
