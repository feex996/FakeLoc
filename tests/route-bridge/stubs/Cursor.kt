package android.database

interface Cursor : AutoCloseable {
    fun moveToFirst(): Boolean
    fun getColumnIndexOrThrow(column: String): Int
    fun isNull(index: Int): Boolean
    fun getLong(index: Int): Long
    fun getString(index: Int): String?
    fun getDouble(index: Int): Double
    override fun close()
}
