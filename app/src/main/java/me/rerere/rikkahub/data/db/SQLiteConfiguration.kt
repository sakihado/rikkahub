package me.rerere.rikkahub.data.db

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import io.requery.android.database.sqlite.SQLiteCustomExtension
import io.requery.android.database.sqlite.SQLiteDatabase
import io.requery.android.database.sqlite.SQLiteDatabaseConfiguration
import java.io.File

/** Use the same SQLite extensions for the live database and backup validation. */
internal object SQLiteConfiguration {
    const val DATABASE_NAME = "rikka_hub"

    fun configure(context: Context, configuration: SQLiteDatabaseConfiguration): SQLiteDatabaseConfiguration {
        configuration.customExtensions.add(
            SQLiteCustomExtension(context.applicationInfo.nativeLibraryDir + "/libsimple", null)
        )
        return configuration
    }

    fun openReadOnly(context: Context, databaseFile: File): SQLiteDatabase {
        require(databaseFile.isFile) { "Database file not found" }
        val configuration = configure(
            context,
            SQLiteDatabaseConfiguration(databaseFile.absolutePath, SQLiteDatabase.OPEN_READONLY)
        )
        return SQLiteDatabase.openDatabase(configuration, null) {
            error("Database is corrupt")
        }
    }

    fun openHelperFactory(context: Context): SupportSQLiteOpenHelper.Factory = keepFilesOnCorruption(
        RequerySQLiteOpenHelperFactory(
            listOf(RequerySQLiteOpenHelperFactory.ConfigurationOptions { configure(context, it) })
        )
    )
}

/** Decorate the factory used by Room without changing its normal callback flow. */
internal fun keepFilesOnCorruption(delegate: SupportSQLiteOpenHelper.Factory): SupportSQLiteOpenHelper.Factory =
    KeepFilesOnCorruptionFactory(delegate)

/** Protect the live database and its sidecars from SupportSQLiteOpenHelper's default deletion callback. */
internal class KeepFilesOnCorruptionFactory(
    private val delegate: SupportSQLiteOpenHelper.Factory,
) : SupportSQLiteOpenHelper.Factory {
    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper =
        delegate.create(
            SupportSQLiteOpenHelper.Configuration(
                context = configuration.context,
                name = configuration.name,
                callback = KeepFilesOnCorruptionCallback(configuration.callback),
                useNoBackupDirectory = configuration.useNoBackupDirectory,
                allowDataLossOnRecovery = configuration.allowDataLossOnRecovery,
            )
        )
}

internal class KeepFilesOnCorruptionCallback(
    private val delegate: SupportSQLiteOpenHelper.Callback,
) : SupportSQLiteOpenHelper.Callback(delegate.version) {
    override fun onConfigure(db: SupportSQLiteDatabase) = delegate.onConfigure(db)

    override fun onCreate(db: SupportSQLiteDatabase) = delegate.onCreate(db)

    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
        delegate.onUpgrade(db, oldVersion, newVersion)

    override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
        delegate.onDowngrade(db, oldVersion, newVersion)

    override fun onOpen(db: SupportSQLiteDatabase) = delegate.onOpen(db)

    override fun onCorruption(db: SupportSQLiteDatabase) {
        // requery retries once after this callback. Throwing here preserves the failure signal
        // instead of allowing that retry to hide the error or create a replacement database.
        throw IllegalStateException("Database corruption detected; original files were preserved: ${db.path}")
    }
}
