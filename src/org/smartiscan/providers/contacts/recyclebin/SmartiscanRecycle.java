/*
 * Smartiscan: contacts recycle bin (P2.2). Static entry points called from the two hook points
 * in ContactsProvider2 (HOOKS.md "P2.2 ContactsProvider 联系人回收站"). Every entry returns
 * immediately when smartiscan_contacts_recycle_bin is 0, and never throws into the caller's
 * delete: a failed snapshot is logged, that raw contact is skipped and the delete goes on.
 *
 * The bin database is enlisted into the same ContactsTransaction as the delete, so a rollback
 * of the delete also rolls back the snapshot.
 */
package org.smartiscan.providers.contacts.recyclebin;

import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.util.ArraySet;
import android.util.ArrayMap;
import android.util.Log;

import com.android.providers.contacts.ContactsTransaction;
import com.android.providers.contacts.R;

public final class SmartiscanRecycle {
    private static final String TAG = "SmartiscanRecycle";
    private static final String DB_TAG = "recyclebin";
    private static final String SAVEPOINT = "rb_snap";

    private static volatile ArraySet<String> sFirstParty;

    /** Per thread, per ContactsTransaction state. */
    private static final class Pending {
        final ContactsTransaction tx;
        boolean dead;          // bin db unusable for the rest of this transaction
        int failures;
        final ArrayMap<String, Integer> thirdParty = new ArrayMap<>();
        int saved;

        Pending(ContactsTransaction tx) {
            this.tx = tx;
        }
    }

    private static final ThreadLocal<Pending> sPending = new ThreadLocal<>();

    private SmartiscanRecycle() {}

    /**
     * Hook H1 (ContactsProvider2.deleteContact) and H2 (deleteRawContact): called before the raw
     * contact or its contact row is changed.
     *
     * @param db contacts database (already writable, in the transaction)
     * @param tx the current transaction (the bin db is enlisted into it)
     */
    public static void beforeDeleteRawContact(Context context, SQLiteDatabase db,
            ContactsTransaction tx, long rawContactId, boolean callerIsSyncAdapter,
            String callingPackage, boolean inProfileMode) {
        if (inProfileMode || tx == null) {
            return;
        }
        Pending p = null;
        try {
            if (!RecycleSettings.isInitialized()) {
                RecycleNotifier.ensureInit(context);   // once per process
            }
            if (!RecycleSettings.enabled) {
                return;
            }
            if (callerIsSyncAdapter && !RecycleSettings.sync) {
                return;                                // R2
            }
            if (callingPackage != null && callingPackage.equals(context.getPackageName())) {
                return;                                // our own internal cleanups
            }
            p = pending(tx);
            if (p.dead) {
                return;
            }
            final boolean firstParty = callingPackage != null
                    && firstParty(context).contains(callingPackage);
            final long now = System.currentTimeMillis();
            final RecycleSnapshotter.Snapshot s = RecycleSnapshotter.read(context, db,
                    rawContactId, callerIsSyncAdapter, callingPackage, firstParty,
                    RecycleSettings.all, RecycleSettings.retentionDays, now);
            if (s == null) {
                return;
            }

            final SQLiteDatabase rdb = RecycleBinDb.get(context).getWritableDatabase();
            try {
                tx.startTransactionForDb(rdb, DB_TAG, null);
            } catch (RuntimeException e) {
                drop(tx, p);
                throw e;
            }
            rdb.execSQL("SAVEPOINT " + SAVEPOINT);
            try {
                RecycleSnapshotter.write(rdb, s);
                rdb.execSQL("RELEASE " + SAVEPOINT);
            } catch (RuntimeException e) {
                try {
                    rdb.execSQL("ROLLBACK TO " + SAVEPOINT);
                    rdb.execSQL("RELEASE " + SAVEPOINT);
                } catch (RuntimeException e2) {
                    drop(tx, p);
                }
                throw e;
            }
            p.saved++;
            if (!callerIsSyncAdapter && callingPackage != null && !firstParty
                    && !"android".equals(callingPackage)) {
                final Integer old = p.thirdParty.get(callingPackage);
                p.thirdParty.put(callingPackage, (old == null ? 0 : old) + 1);
            }
        } catch (Throwable t) {
            Log.w(TAG, "snapshot of raw contact " + rawContactId + " failed, skipped", t);
            if (p != null) {
                p.failures++;
            }
        }
    }

    /**
     * Hook H3 (ContactsProvider2.onCommitTransactionInternal, contacts mode): hands what this
     * transaction saved to the worker thread (change notification, notification, purge).
     */
    public static void onCommit() {
        final Pending p = sPending.get();
        if (p == null) {
            return;
        }
        sPending.remove();
        try {
            if (p.saved > 0 || p.failures > 0) {
                RecycleNotifier.onCommitted(p.thirdParty, p.failures);
            }
        } catch (Throwable t) {
            Log.w(TAG, "onCommit failed", t);
        }
    }

    private static Pending pending(ContactsTransaction tx) {
        Pending p = sPending.get();
        if (p == null || p.tx != tx) {       // a previous transaction ended (e.g. rolled back)
            p = new Pending(tx);
            sPending.set(p);
        }
        return p;
    }

    /** Takes the bin db out of the transaction so it is rolled back and cannot fail the delete. */
    private static void drop(ContactsTransaction tx, Pending p) {
        p.dead = true;
        final SQLiteDatabase d = tx.removeDbForTag(DB_TAG);
        if (d != null) {
            try {
                d.endTransaction();              // not marked successful: rolls back
            } catch (RuntimeException e) {
                Log.w(TAG, "cannot end bin transaction", e);
            }
        }
    }

    private static ArraySet<String> firstParty(Context context) {
        ArraySet<String> set = sFirstParty;
        if (set == null) {
            set = new ArraySet<>();
            for (String pkg : context.getResources().getStringArray(
                    R.array.config_smartiscanContactsFirstParty)) {
                set.add(pkg);
            }
            sFirstParty = set;
        }
        return set;
    }
}
