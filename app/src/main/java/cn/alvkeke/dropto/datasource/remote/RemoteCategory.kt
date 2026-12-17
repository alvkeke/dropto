package cn.alvkeke.dropto.datasource.remote

import android.util.Log
import cn.alvkeke.dropto.datasource.model.CategoryRecord
import org.json.JSONObject

/** Request body of POST /api/category/create. */
data class CategoryCreateRequest(
    val userCategoryId: Long,
    val title: String,
    val categoryType: Int,
    val flags: Long = 0L,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("user_category_id", userCategoryId)
        .put("title", title)
        .put("category_type", categoryType)
        .put("flags", flags)
}

/** A category as the server stores it. */
data class RemoteCategory(
    val id: Long,
    val userId: Long,
    val userCategoryId: Long,
    val title: String,
    val categoryType: Int,
    val flags: Long,
    val createdAt: Long,
    val updatedAt: Long,
) {
    companion object {
        fun fromJson(json: JSONObject): RemoteCategory = RemoteCategory(
            id = json.getLong("id"),
            userId = json.getLong("user_id"),
            userCategoryId = json.getLong("user_category_id"),
            title = json.getString("title"),
            categoryType = json.getInt("category_type"),
            flags = json.optLong("flags", 0L),
            createdAt = json.optLong("created_at"),
            updatedAt = json.optLong("updated_at"),
        )
    }
}

/** Response body of POST /api/category/create. */
data class CategoryCreateResponse(val category: RemoteCategory) {
    companion object {
        fun fromJson(data: JSONObject): CategoryCreateResponse =
            CategoryCreateResponse(RemoteCategory.fromJson(data.getJSONObject("category")))
    }
}

internal class RemoteCategoryApi(
    private val post: suspend (path: String, payload: JSONObject) -> RemoteDataSource.Response
) {
    suspend fun create(record: CategoryRecord, flags: Long = 0L): RemoteDataSource.PushResult {
        if (record.id <= 0) {
            Log.e(TAG, "Refuse to push a category without a usable id: ${record.id}")
            return RemoteDataSource.PushResult.FAILED
        }

        val payload = CategoryCreateRequest(
            userCategoryId = record.id,
            title = record.title,
            categoryType = record.type,
            flags = flags,
        ).toJson()
        return when (val response = post(CATEGORY_CREATE_PATH, payload)) {
            is RemoteDataSource.Response.Ok -> try {
                CategoryCreateResponse.fromJson(response.data)
                RemoteDataSource.PushResult.SUCCESS
            } catch (e: Exception) {
                Log.e(TAG, "Unexpected category create response: ${response.data}", e)
                RemoteDataSource.PushResult.FAILED
            }
            is RemoteDataSource.Response.Failed -> if (isCategoryConflict(response)) {
                RemoteDataSource.PushResult.CONFLICT
            } else {
                RemoteDataSource.PushResult.FAILED
            }
            RemoteDataSource.Response.Unauthorized -> RemoteDataSource.PushResult.FAILED
        }
    }

    private fun isCategoryConflict(response: RemoteDataSource.Response.Failed): Boolean =
        response.status == 400 && response.error?.startsWith("category already exists") == true

    companion object {
        private const val TAG = "RemoteCategoryApi"
        private const val CATEGORY_CREATE_PATH = "/api/category/create"
    }
}
