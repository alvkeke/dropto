package cn.alvkeke.dropto.datasource.model

/*
 * The records handed over between the runtime and a data source. Every source reads and writes the
 * same set, anything a single source needs for its own bookkeeping (row ids, etags, upload state)
 * stays inside that source instead of being added here.
 */

/** The id a record carries while the data source still has to assign one. */
const val ID_NOT_ASSIGNED: Long = -1
