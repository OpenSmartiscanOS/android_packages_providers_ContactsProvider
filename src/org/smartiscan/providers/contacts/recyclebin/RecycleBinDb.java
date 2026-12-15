/*
 * Smartiscan: contacts recycle bin (P2.2). Separate sqlite file in the provider's database
 * directory; enlisted into the ContactsTransaction of the delete that fills it (see
 * SmartiscanRecycle). Replaces A11 recyclebin.db (RecycleBinDatabaseHelper).
 */
package org.smartiscan.providers.contacts.recyclebin;

import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

public final class RecycleBinDb extends SQLiteOpenHelper {
    public static final String FILE_NAME = "contacts_recycle.db";
    static final int VERSION = 1;

    public static final String T_RAW = "recycle_raw_contacts";
    public static final String T_DATA = "recycle_data";
    public static final String T_PHOTO = "recycle_photo";

    private static RecycleBinDb sInstance;

    public static synchronized RecycleBinDb get(Context context) {
        if (sInstance == null) {
            final Context app = context.getApplicationContext(); // null while providers are created
            sInstance = new RecycleBinDb(app != null ? app : context);
        }
        return sInstance;
    }

    /** True if the bin file already exists (a disabled bin never creates it). */
    public static boolean exists(Context context) {
        return context.getDatabasePath(FILE_NAME).exists();
    }

    private RecycleBinDb(Context context) {
        super(context, FILE_NAME, null, VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE " + T_RAW + " ("
                + "_id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "orig_raw_contact_id INTEGER, orig_contact_id INTEGER, lookup_key TEXT,"
                + "account_name TEXT, account_type TEXT, data_set TEXT,"
                + "display_name TEXT, display_name_alt TEXT, sort_key TEXT, sort_key_alt TEXT,"
                + "phonebook_label TEXT, phonebook_bucket INTEGER,"
                + "phonebook_label_alt TEXT, phonebook_bucket_alt INTEGER,"
                + "starred INTEGER NOT NULL DEFAULT 0, pinned INTEGER NOT NULL DEFAULT 0,"
                + "custom_ringtone TEXT, send_to_voicemail INTEGER NOT NULL DEFAULT 0,"
                + "has_photo INTEGER NOT NULL DEFAULT 0,"      // 1 = original photo in recycle_photo
                + "photo_skipped INTEGER NOT NULL DEFAULT 0,"  // 1 = a photo exceeded its size cap
                + "truncated INTEGER NOT NULL DEFAULT 0,"      // 1 = rows or text cut at the limits
                + "calling_package TEXT, caller_is_sync_adapter INTEGER NOT NULL DEFAULT 0,"
                + "recycle_date INTEGER NOT NULL,"             // ms
                + "expire_date INTEGER"                        // ms, NULL = keep
                + ")");
        db.execSQL("CREATE TABLE " + T_DATA + " ("
                + "_id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "recycle_id INTEGER NOT NULL,"
                + "mimetype TEXT NOT NULL,"
                + "is_primary INTEGER, is_super_primary INTEGER,"
                + "data1 TEXT, data2 TEXT, data3 TEXT, data4 TEXT, data5 TEXT, data6 TEXT,"
                + "data7 TEXT, data8 TEXT, data9 TEXT, data10 TEXT, data11 TEXT, data12 TEXT,"
                + "data13 TEXT, data14 TEXT, data15 BLOB,"
                + "group_title TEXT, group_source_id TEXT"
                + ")");
        db.execSQL("CREATE TABLE " + T_PHOTO + " ("
                + "recycle_id INTEGER PRIMARY KEY, photo BLOB NOT NULL)");
        db.execSQL("CREATE INDEX recycle_data_by_recycle ON " + T_DATA + "(recycle_id)");
        db.execSQL("CREATE INDEX recycle_by_date ON " + T_RAW + "(recycle_date)");
        db.execSQL("CREATE TRIGGER recycle_cascade BEFORE DELETE ON " + T_RAW + " BEGIN "
                + "DELETE FROM " + T_DATA + " WHERE recycle_id = OLD._id;"
                + "DELETE FROM " + T_PHOTO + " WHERE recycle_id = OLD._id; END");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // Version 1 only.
    }
}
