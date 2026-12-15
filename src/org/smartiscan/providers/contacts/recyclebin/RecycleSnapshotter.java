/*
 * Smartiscan: contacts recycle bin (P2.2). Reads one raw contact (plus contact-level fields and
 * data rows) from contacts2.db and writes it into the bin. Replaces A11
 * RecycleBinHelper.recycleRawContact. All limits come from RecycleLimits.
 */
package org.smartiscan.providers.contacts.recyclebin;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

final class RecycleSnapshotter {
    private static final String TAG = "SmartiscanRecycle";

    private static final String SIM_ACCOUNT_TYPE = "com.android.sim";
    private static final String MIME_PHONE = "vnd.android.cursor.item/phone_v2";
    private static final String MIME_EMAIL = "vnd.android.cursor.item/email_v2";
    private static final String MIME_GROUP = "vnd.android.cursor.item/group_membership";
    private static final String MIME_PHOTO = "vnd.android.cursor.item/photo";

    private static final String[] RAW_COLS = {
        "r.contact_id", "r.display_name", "r.display_name_alt", "r.sort_key", "r.sort_key_alt",
        "r.phonebook_label", "r.phonebook_bucket", "r.phonebook_label_alt",
        "r.phonebook_bucket_alt", "r.starred", "r.pinned", "r.custom_ringtone",
        "r.send_to_voicemail", "a.account_name", "a.account_type", "a.data_set"
    };

    /** A fully read raw contact, not yet written. */
    static final class Snapshot {
        final ContentValues raw = new ContentValues();
        final List<ContentValues> data = new ArrayList<>();
        byte[] fullPhoto;
    }

    private RecycleSnapshotter() {}

    /**
     * Read phase (contacts db only). Returns null when the raw contact must not be saved:
     * missing / already deleted (R4), SIM account (R5), or no phone/email and caller not first
     * party and "recycle_all" off (R6).
     */
    static Snapshot read(Context context, SQLiteDatabase db, long rawContactId,
            boolean callerIsSyncAdapter, String callingPackage, boolean firstParty,
            boolean saveAll, int retentionDays, long now) {
        final Snapshot s = new Snapshot();
        final ContentValues raw = s.raw;
        long contactId;

        final StringBuilder sql = new StringBuilder("SELECT ");
        for (int i = 0; i < RAW_COLS.length; i++) {
            sql.append(i == 0 ? "" : ",").append(RAW_COLS[i]);
        }
        sql.append(" FROM raw_contacts r LEFT JOIN accounts a ON r.account_id=a._id"
                + " WHERE r._id=? AND r.deleted=0");
        try (Cursor c = db.rawQuery(sql.toString(), new String[] {String.valueOf(rawContactId)})) {
            if (!c.moveToFirst()) {
                return null;
            }
            if (SIM_ACCOUNT_TYPE.equals(c.getString(14))) {
                return null;
            }
            contactId = c.isNull(0) ? 0 : c.getLong(0);
            raw.put("display_name", cut(c.getString(1)));
            raw.put("display_name_alt", cut(c.getString(2)));
            raw.put("sort_key", cut(c.getString(3)));
            raw.put("sort_key_alt", cut(c.getString(4)));
            raw.put("phonebook_label", cut(c.getString(5)));
            raw.put("phonebook_bucket", c.isNull(6) ? null : c.getLong(6));
            raw.put("phonebook_label_alt", cut(c.getString(7)));
            raw.put("phonebook_bucket_alt", c.isNull(8) ? null : c.getLong(8));
            raw.put("starred", c.getInt(9));
            raw.put("pinned", c.getInt(10));
            raw.put("custom_ringtone", cut(c.getString(11)));
            raw.put("send_to_voicemail", c.getInt(12));
            raw.put("account_name", cut(c.getString(13)));
            raw.put("account_type", cut(c.getString(14)));
            raw.put("data_set", cut(c.getString(15)));
        }
        raw.put("orig_raw_contact_id", rawContactId);

        if (contactId != 0) {
            // Contact-level values win; the contact row is still there at both hook points.
            try (Cursor c = db.rawQuery("SELECT starred, pinned, custom_ringtone,"
                    + " send_to_voicemail, lookup FROM contacts WHERE _id=?",
                    new String[] {String.valueOf(contactId)})) {
                if (c.moveToFirst()) {
                    raw.put("starred", c.getInt(0));
                    raw.put("pinned", c.getInt(1));
                    raw.put("custom_ringtone", cut(c.getString(2)));
                    raw.put("send_to_voicemail", c.getInt(3));
                    raw.put("lookup_key", cut(c.getString(4)));
                    raw.put("orig_contact_id", contactId);
                }
            }
        }

        boolean truncated = false;
        boolean photoSkipped = false;
        boolean hasPhoneOrEmail = false;
        long fullPhotoFileId = 0;

        final StringBuilder dsql = new StringBuilder(
                "SELECT m.mimetype, d.is_primary, d.is_super_primary");
        for (int i = 1; i <= 15; i++) {
            dsql.append(",d.data").append(i);
        }
        dsql.append(" FROM data d JOIN mimetypes m ON d.mimetype_id=m._id"
                + " WHERE d.raw_contact_id=? ORDER BY d._id LIMIT ")
                .append(RecycleLimits.MAX_DATA_ROWS_PER_ITEM + 1);
        try (Cursor c = db.rawQuery(dsql.toString(), new String[] {String.valueOf(rawContactId)})) {
            while (c.moveToNext()) {
                if (s.data.size() >= RecycleLimits.MAX_DATA_ROWS_PER_ITEM) {
                    truncated = true;
                    break;
                }
                final String mime = c.getString(0);
                if (mime == null) {
                    continue;
                }
                final ContentValues row = new ContentValues();
                row.put("mimetype", mime);
                row.put("is_primary", c.getInt(1));
                row.put("is_super_primary", c.getInt(2));
                for (int i = 1; i <= 15; i++) {
                    final int col = 2 + i;
                    final String name = "data" + i;
                    switch (c.getType(col)) {
                        case Cursor.FIELD_TYPE_NULL:
                            break;
                        case Cursor.FIELD_TYPE_BLOB: {
                            final byte[] b = c.getBlob(col);
                            if (b.length <= RecycleLimits.MAX_THUMBNAIL_BYTES) {
                                row.put(name, b);
                            } else {
                                photoSkipped = true;
                            }
                            break;
                        }
                        default: {
                            final String v = c.getString(col);
                            if (v != null && v.length() > RecycleLimits.MAX_TEXT_CHARS) {
                                truncated = true;
                            }
                            row.put(name, cut(v));
                        }
                    }
                }
                if (MIME_PHONE.equals(mime) || MIME_EMAIL.equals(mime)) {
                    hasPhoneOrEmail = true;
                } else if (MIME_GROUP.equals(mime)) {
                    addGroupInfo(db, row);
                } else if (MIME_PHOTO.equals(mime) && fullPhotoFileId == 0) {
                    try {
                        fullPhotoFileId = Long.parseLong(row.getAsString("data14"));
                    } catch (RuntimeException e) {
                        // no photo file
                    }
                }
                s.data.add(row);
            }
        }

        if (!(firstParty || saveAll || hasPhoneOrEmail)) {
            return null;
        }

        if (fullPhotoFileId > 0) {
            final File dir = context.getFilesDir();
            final File f = new File(new File(dir, "photos"), String.valueOf(fullPhotoFileId));
            if (f.isFile()) {
                if (f.length() > RecycleLimits.MAX_FULL_PHOTO_BYTES
                        || dir.getUsableSpace() < RecycleLimits.MIN_FREE_BYTES_FOR_FULL_PHOTO) {
                    photoSkipped = true;
                } else {
                    s.fullPhoto = readFile(f);
                    if (s.fullPhoto == null) {
                        photoSkipped = true;
                    }
                }
            }
        }

        raw.put("has_photo", s.fullPhoto != null ? 1 : 0);
        raw.put("photo_skipped", photoSkipped ? 1 : 0);
        raw.put("truncated", truncated ? 1 : 0);
        raw.put("calling_package", callingPackage);
        raw.put("caller_is_sync_adapter", callerIsSyncAdapter ? 1 : 0);
        raw.put("recycle_date", now);
        if (retentionDays > 0) {
            raw.put("expire_date", now + retentionDays * 86400000L);
        }
        return s;
    }

    /** Write phase (bin db, inside the caller's savepoint). Returns the new item id. */
    static long write(SQLiteDatabase rdb, Snapshot s) {
        final long id = rdb.insertOrThrow(RecycleBinDb.T_RAW, null, s.raw);
        for (ContentValues row : s.data) {
            row.put("recycle_id", id);
            rdb.insertOrThrow(RecycleBinDb.T_DATA, null, row);
        }
        if (s.fullPhoto != null) {
            final ContentValues p = new ContentValues();
            p.put("recycle_id", id);
            p.put("photo", s.fullPhoto);
            rdb.insertOrThrow(RecycleBinDb.T_PHOTO, null, p);
        }
        return id;
    }

    /** group_membership.data1 is a groups row id; keep title and source id so restore can remap. */
    private static void addGroupInfo(SQLiteDatabase db, ContentValues row) {
        final String gid = row.getAsString("data1");
        if (gid == null) {
            return;
        }
        try (Cursor g = db.rawQuery("SELECT title, sourceid FROM groups WHERE _id=?",
                new String[] {gid})) {
            if (g.moveToFirst()) {
                row.put("group_title", cut(g.getString(0)));
                row.put("group_source_id", cut(g.getString(1)));
            }
        }
    }

    private static String cut(String v) {
        return v != null && v.length() > RecycleLimits.MAX_TEXT_CHARS
                ? v.substring(0, RecycleLimits.MAX_TEXT_CHARS) : v;
    }

    private static byte[] readFile(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            final byte[] buf = new byte[(int) f.length()];
            int off = 0;
            while (off < buf.length) {
                final int n = in.read(buf, off, buf.length - off);
                if (n < 0) {
                    break;
                }
                off += n;
            }
            return off == buf.length ? buf : null;
        } catch (IOException e) {
            Log.w(TAG, "cannot read photo file " + f.getName(), e);
            return null;
        }
    }
}
