package cn.alvkeke.dropto.datasource.model

/**
 * A note as a data source stores it. The state flags are single fields here, their bit layout is
 * a storage detail that stays inside each source.
 */
data class NoteRecord(
    val id: Long,
    val categoryId: Long,
    val text: String?,
    val createTime: Long,
    val sender: String?,
    val deleted: Boolean,
    val edited: Boolean,
    val synced: Boolean,
    val forceNewGroup: Boolean,
    val reactions: List<String>,
    val attachments: List<AttachmentRecord>,
)
