/*
 * Smartiscan: contacts recycle bin (P2.2). Read / permanent-delete interface of the bin
 * (A11 RecycleBinProvider, authority contacts_recycle_bin). Restore is done by the contacts app
 * through the public ContactsContract API, then deleting the item here.
 *
 * Access: org.smartiscan.permission.CONTACTS_RECYCLE_BIN (signature|privileged) set on the
 * provider in the manifest and checked again here. insert/update are not supported. Queries use
 * a strict builder with a column whitelist; no arbitrary SQL.
 *
 *   content://org.smartiscan.contacts.recyclebin/raw_contacts        query; delete (_id IN (?,..))
 *   content://org.smartiscan.contacts.recyclebin/raw_contacts/#      query; delete
 *   content://org.smartiscan.contacts.recyclebin/data                query (recycle_id=? / IN)
 *   content://org.smartiscan.contacts.recyclebin/photo/#             openFile "r": original photo
 */
package org.smartiscan.providers.contacts.recyclebin;

import android.content.ContentProvider;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.UriMatcher;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteQueryBuilder;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.util.ArrayMap;
import android.util.Log;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.OutputStream;
import java.util.regex.Pattern;

public class RecycleBinProvider extends ContentProvider {
    private static final String TAG = "SmartiscanRecycle";

    public static final String AUTHORITY = "org.smartiscan.contacts.recyclebin";
    public static final String PERMISSION = "org.smartiscan.permission.CONTACTS_RECYCLE_BIN";
    public static final Uri RAW_CONTACTS_URI = Uri.parse("content://" + AUTHORITY + "/raw_contacts");

    private static final int RAW_CONTACTS = 1;
    private static final int RAW_CONTACT_ID = 2;
    private static final int DATA = 3;
    private static final int PHOTO_ID = 4;

    private static final UriMatcher sMatcher = new UriMatcher(UriMatcher.NO_MATCH);
    static {
        sMatcher.addURI(AUTHORITY, "raw_contacts", RAW_CONTACTS);
        sMatcher.addURI(AUTHORITY, "raw_contacts/#", RAW_CONTACT_ID);
        sMatcher.addURI(AUTHORITY, "data", DATA);
        sMatcher.addURI(AUTHORITY, "photo/#", PHOTO_ID);
    }

    private static final String[] RAW_COLUMNS = {
        "_id", "orig_raw_contact_id", "orig_contact_id", "lookup_key", "account_name",
        "account_type", "data_set", "display_name", "display_name_alt", "sort_key",
        "sort_key_alt", "phonebook_label", "phonebook_bucket", "phonebook_label_alt",
        "phonebook_bucket_alt", "starred", "pinned", "custom_ringtone", "send_to_voicemail",
        "has_photo", "photo_skipped", "truncated", "calling_package", "caller_is_sync_adapter",
        "recycle_date", "expire_date"
    };
    private static final String[] DATA_COLUMNS = {
        "_id", "recycle_id", "mimetype", "is_primary", "is_super_primary",
        "data1", "data2", "data3", "data4", "data5", "data6", "data7", "data8", "data9",
        "data10", "data11", "data12", "data13", "data14", "data15",
        "group_title", "group_source_id"
    };

    private static final Pattern IN_IDS = Pattern.compile("^\\s*_id\\s+IN\\s*\\(\\s*\\?(\\s*,\\s*\\?)*\\s*\\)\\s*$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RECYCLE_ID_EQ = Pattern.compile("^\\s*recycle_id\\s*=\\s*\\?\\s*$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RECYCLE_ID_IN = Pattern.compile(
            "^\\s*recycle_id\\s+IN\\s*\\(\\s*\\?(\\s*,\\s*\\?)*\\s*\\)\\s*$", Pattern.CASE_INSENSITIVE);

    @Override
    public boolean onCreate() {
        // Warm up the settings cache and the retention purge off the caller's path.
        RecycleNotifier.ensureInit(getContext());
        RecycleNotifier.schedulePurge(30_000);
        return true;
    }

    private void enforce() {
        if (getContext().checkCallingOrSelfPermission(PERMISSION)
                != PackageManager.PERMISSION_GRANTED) {
            throw new SecurityException("Requires " + PERMISSION);
        }
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs,
            String sortOrder) {
        return query(uri, projection, selection, selectionArgs, sortOrder, null);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs,
            String sortOrder, CancellationSignal signal) {
        enforce();
        final int match = sMatcher.match(uri);
        final SQLiteQueryBuilder qb = new SQLiteQueryBuilder();
        qb.setStrict(true);
        qb.setStrictColumns(true);
        qb.setStrictGrammar(true);
        final String[] columns;
        switch (match) {
            case RAW_CONTACTS:
                qb.setTables(RecycleBinDb.T_RAW);
                qb.setProjectionMap(map(RAW_COLUMNS));
                columns = RAW_COLUMNS;
                if (sortOrder == null) {
                    sortOrder = "recycle_date DESC, _id DESC";
                }
                break;
            case RAW_CONTACT_ID:
                qb.setTables(RecycleBinDb.T_RAW);
                qb.setProjectionMap(map(RAW_COLUMNS));
                qb.appendWhere("_id=" + ContentUris.parseId(uri));
                columns = RAW_COLUMNS;
                break;
            case DATA:
                if (selection == null
                        || !(RECYCLE_ID_EQ.matcher(selection).matches()
                                || RECYCLE_ID_IN.matcher(selection).matches())) {
                    throw new IllegalArgumentException(
                            "data query needs selection 'recycle_id=?' or 'recycle_id IN (?,..)'");
                }
                checkArgs(selectionArgs);
                qb.setTables(RecycleBinDb.T_DATA);
                qb.setProjectionMap(map(DATA_COLUMNS));
                columns = DATA_COLUMNS;
                if (sortOrder == null) {
                    sortOrder = "_id";
                }
                break;
            default:
                throw new IllegalArgumentException("Unsupported query uri " + uri);
        }
        if (!RecycleBinDb.exists(getContext())) {
            // A bin that was never used (or never enabled) is empty; do not create the file.
            return new MatrixCursor(projection != null ? projection : columns, 0);
        }
        final SQLiteDatabase db = RecycleBinDb.get(getContext()).getReadableDatabase();
        final Cursor c = qb.query(db, projection, selection, selectionArgs, null, null,
                sortOrder, null, signal);
        c.setNotificationUri(getContext().getContentResolver(), RAW_CONTACTS_URI);
        return c;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        enforce();
        final int match = sMatcher.match(uri);
        final int n;
        if (!RecycleBinDb.exists(getContext())) {
            return 0;
        }
        final SQLiteDatabase db = RecycleBinDb.get(getContext()).getWritableDatabase();
        switch (match) {
            case RAW_CONTACT_ID:
                n = db.delete(RecycleBinDb.T_RAW, "_id=?",
                        new String[] {String.valueOf(ContentUris.parseId(uri))});
                break;
            case RAW_CONTACTS:
                if (selection == null || !IN_IDS.matcher(selection).matches()) {
                    throw new IllegalArgumentException("delete needs selection '_id IN (?,..)'");
                }
                checkArgs(selectionArgs);
                n = db.delete(RecycleBinDb.T_RAW, selection, selectionArgs);
                break;
            default:
                throw new IllegalArgumentException("Unsupported delete uri " + uri);
        }
        if (n > 0) {
            getContext().getContentResolver().notifyChange(RAW_CONTACTS_URI, null);
        }
        return n;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        enforce();
        if (sMatcher.match(uri) != PHOTO_ID || !"r".equals(mode)) {
            throw new FileNotFoundException("Unsupported " + uri + " mode " + mode);
        }
        if (!RecycleBinDb.exists(getContext())) {
            throw new FileNotFoundException("no photo");
        }
        final SQLiteDatabase db = RecycleBinDb.get(getContext()).getReadableDatabase();
        byte[] photo = null;
        try (Cursor c = db.query(RecycleBinDb.T_PHOTO, new String[] {"photo"}, "recycle_id=?",
                new String[] {String.valueOf(ContentUris.parseId(uri))}, null, null, null)) {
            if (c.moveToFirst()) {
                photo = c.getBlob(0);
            }
        }
        if (photo == null) {
            throw new FileNotFoundException("no photo");
        }
        try {
            final ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createReliablePipe();
            final byte[] bytes = photo;
            new Thread(() -> {
                try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                    out.write(bytes);
                } catch (IOException e) {
                    Log.w(TAG, "photo pipe closed early");
                }
            }, "RecyclePhotoPipe").start();
            return pipe[0];
        } catch (IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
    }

    private static void checkArgs(String[] args) {
        if (args == null || args.length == 0 || args.length > RecycleLimits.MAX_IDS_PER_REQUEST) {
            throw new IllegalArgumentException("1.." + RecycleLimits.MAX_IDS_PER_REQUEST
                    + " selection args required");
        }
        for (String a : args) {
            if (a == null || a.length() > 18 || !a.matches("\\d+")) {
                throw new IllegalArgumentException("selection args must be numeric ids");
            }
        }
    }

    private static ArrayMap<String, String> map(String[] columns) {
        final ArrayMap<String, String> m = new ArrayMap<>();
        for (String c : columns) {
            m.put(c, c);
        }
        return m;
    }

    @Override
    public String getType(Uri uri) {
        switch (sMatcher.match(uri)) {
            case RAW_CONTACTS: return "vnd.android.cursor.dir/org.smartiscan.recycle_raw_contact";
            case RAW_CONTACT_ID: return "vnd.android.cursor.item/org.smartiscan.recycle_raw_contact";
            case DATA: return "vnd.android.cursor.dir/org.smartiscan.recycle_data";
            case PHOTO_ID: return "image/*";
            default: return null;
        }
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("The recycle bin is filled by ContactsProvider only");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("The recycle bin is read-only");
    }
}
