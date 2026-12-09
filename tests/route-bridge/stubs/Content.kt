package android.content

import android.database.Cursor
import android.net.Uri

open class Context(open val contentResolver: ContentResolver)

abstract class ContentResolver {
    abstract fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor?
}
