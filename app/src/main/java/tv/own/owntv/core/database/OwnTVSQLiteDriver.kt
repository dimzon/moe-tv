package tv.own.owntv.core.database

import android.annotation.SuppressLint
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.AndroidSQLiteConnection

/**
 * Platform SQLite driver that opens the database with [OwnTVDatabaseErrorHandler] instead of
 * Android's `DefaultDatabaseErrorHandler`.
 *
 * [androidx.sqlite.driver.AndroidSQLiteDriver] hardcodes
 * `SQLiteDatabase.openOrCreateDatabase(fileName, null)`, which installs the default corruption
 * handler. On corruption that handler closes the database and deletes the file — leaving Room's
 * single passthrough connection permanently dead and the user's data gone. This driver keeps the
 * public driver contract (`hasConnectionPool = true`, same statement/connection wrapper) and only
 * swaps the error handler.
 */
@SuppressLint("RestrictedApi") // AndroidSQLiteConnection is the driver's own public LIBRARY_GROUP bridge.
internal class OwnTVSQLiteDriver(
    context: Context,
) : SQLiteDriver {
    private val errorHandler = OwnTVDatabaseErrorHandler(context)

    override val hasConnectionPool: Boolean
        get() = true

    override fun open(fileName: String): SQLiteConnection {
        val database = SQLiteDatabase.openDatabase(
            fileName,
            null,
            SQLiteDatabase.CREATE_IF_NECESSARY,
            errorHandler,
        )
        return AndroidSQLiteConnection(database)
    }
}
