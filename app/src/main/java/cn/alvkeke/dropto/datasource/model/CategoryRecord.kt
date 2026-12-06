package cn.alvkeke.dropto.datasource.model

/**
 * A category as a data source stores it, [type] is the stored kind of the category, the source keeps
 * it as it was handed over.
 */
data class CategoryRecord(
    val id: Long,
    val title: String,
    val type: Int,
    val previewText: String?,
)
