/*
 * Smartiscan: contacts recycle bin (P2.2). Everything that must not run inside the delete
 * transaction or on the caller's binder thread: change notification, the third-party delete
 * notification (60 s debounce per package, as A11 RecycleNotificationTrigger) and the purge by
 * retention / max items / hard cap.
 */
package org.smartiscan.providers.contacts.recyclebin;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.sqlite.SQLiteDatabase;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.ArrayMap;
import android.util.Log;

import com.android.providers.contacts.R;

import java.util.Map;

final class RecycleNotifier {
    private static final String TAG = "SmartiscanRecycle";

    static final String CHANNEL_ID = "contacts_recycle";
    static final String ACTION_RECYCLE_BIN = "org.smartiscan.action.RECYCLE_BIN";
    static final String CONTACTS_APP_PACKAGE = "org.smartiscan.contacts";
    private static final String FAIL_TAG = "recycle_failed";
    private static final long DEBOUNCE_MS = 60_000L;

    private static Context sContext;
    private static Handler sHandler;
    // Touched only on sHandler's thread.
    private static final ArrayMap<String, Integer> sCounts = new ArrayMap<>();
    private static final ArrayMap<String, Runnable> sTimers = new ArrayMap<>();

    private RecycleNotifier() {}

    /** Creates the worker thread and the settings cache. Idempotent; the first call may read Settings. */
    static synchronized void ensureInit(Context context) {
        if (sHandler == null) {
            // Providers are created before the Application: getApplicationContext() can still be null here
            final Context app = context.getApplicationContext();
            sContext = app != null ? app : context;
            final HandlerThread t = new HandlerThread("SmartiscanRecycle");
            t.start();
            sHandler = new Handler(t.getLooper());
        }
        RecycleSettings.init(sContext, sHandler);
    }

    /** Called by hook after a transaction that saved/failed items committed. Never blocks. */
    static void onCommitted(Map<String, Integer> thirdPartyCounts, int failures) {
        final Handler h = sHandler;
        if (h == null) {
            return;
        }
        final ArrayMap<String, Integer> counts = new ArrayMap<>();
        counts.putAll(thirdPartyCounts);
        h.post(() -> {
            // Slightly late so observers do not read before the commit finished.
            h.postDelayed(RecycleNotifier::notifyBinChanged, 300);
            for (int i = 0; i < counts.size(); i++) {
                addCount(counts.keyAt(i), counts.valueAt(i));
            }
            if (failures > 0) {
                postFailure();
            }
            schedulePurge(2000);
        });
    }

    static void onSettingsChanged() {
        schedulePurge(2000);
    }

    static void schedulePurge(long delayMs) {
        final Handler h = sHandler;
        if (h == null) {
            return;
        }
        h.removeCallbacks(sPurge);
        h.postDelayed(sPurge, delayMs);
    }

    private static final Runnable sPurge = RecycleNotifier::purge;

    private static void notifyBinChanged() {
        sContext.getContentResolver().notifyChange(RecycleBinProvider.RAW_CONTACTS_URI, null);
    }

    // ---- notification ----------------------------------------------------------------------

    private static void addCount(String pkg, int n) {
        final Integer old = sCounts.get(pkg);
        sCounts.put(pkg, (old == null ? 0 : old) + n);
        final Runnable previous = sTimers.get(pkg);
        if (previous != null) {
            sHandler.removeCallbacks(previous);
        }
        final Runnable r = () -> {
            sTimers.remove(pkg);
            final Integer count = sCounts.remove(pkg);
            if (count != null && count > 0) {
                postDeleted(pkg, count);
            }
        };
        sTimers.put(pkg, r);
        sHandler.postDelayed(r, DEBOUNCE_MS);
    }

    private static NotificationManager manager() {
        final NotificationManager nm = sContext.getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL_ID,
                    sContext.getString(R.string.smartiscan_recycle_channel),
                    NotificationManager.IMPORTANCE_LOW));
        }
        return nm;
    }

    private static void postDeleted(String pkg, int count) {
        try {
            final NotificationManager nm = manager();
            if (nm == null) {
                return;
            }
            String label = pkg;
            try {
                final PackageManager pm = sContext.getPackageManager();
                label = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
            } catch (PackageManager.NameNotFoundException e) {
                // use the package name
            }
            final Intent open = new Intent(ACTION_RECYCLE_BIN).setPackage(CONTACTS_APP_PACKAGE)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            final PendingIntent pi = PendingIntent.getActivity(sContext, 0, open,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            final Notification n = new Notification.Builder(sContext, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_menu_delete)
                    .setContentTitle(sContext.getString(R.string.smartiscan_recycle_title, label))
                    .setContentText(count == 1
                            ? sContext.getString(R.string.smartiscan_recycle_content_one)
                            : sContext.getString(R.string.smartiscan_recycle_content_many, count))
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build();
            nm.notify(pkg, 1, n);
        } catch (RuntimeException e) {
            Log.w(TAG, "cannot post recycle notification", e);
        }
    }

    private static void postFailure() {
        try {
            final NotificationManager nm = manager();
            if (nm == null) {
                return;
            }
            final Notification n = new Notification.Builder(sContext, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_menu_delete)
                    .setContentText(sContext.getString(R.string.smartiscan_recycle_failed))
                    .setAutoCancel(true)
                    .build();
            nm.notify(FAIL_TAG, 1, n);
        } catch (RuntimeException e) {
            Log.w(TAG, "cannot post recycle failure notification", e);
        }
    }

    // ---- purge -----------------------------------------------------------------------------

    /** Runs on the worker thread. Removes at most RecycleLimits.PURGE_BATCH items per run. */
    private static void purge() {
        try {
            if (!RecycleBinDb.exists(sContext)) {
                return;
            }
            final SQLiteDatabase db = RecycleBinDb.get(sContext).getWritableDatabase();
            final long now = System.currentTimeMillis();
            int removed = 0;
            boolean more = false;

            final int days = RecycleSettings.retentionDays;
            if (days > 0) {
                removed += db.delete(RecycleBinDb.T_RAW, "_id IN (SELECT _id FROM "
                        + RecycleBinDb.T_RAW + " WHERE (expire_date IS NOT NULL AND expire_date <= ?)"
                        + " OR recycle_date <= ? ORDER BY recycle_date LIMIT "
                        + RecycleLimits.PURGE_BATCH + ")",
                        new String[] {String.valueOf(now),
                                String.valueOf(now - days * 86400000L)});
                more = removed >= RecycleLimits.PURGE_BATCH;
            }

            final int userMax = RecycleSettings.maxItems;
            final int limit = userMax > 0 ? Math.min(userMax, RecycleLimits.HARD_MAX_ITEMS)
                    : RecycleLimits.HARD_MAX_ITEMS;
            final long count = android.database.DatabaseUtils.queryNumEntries(db, RecycleBinDb.T_RAW);
            final long excess = count - removed - limit;
            if (excess > 0) {
                final int room = RecycleLimits.PURGE_BATCH - removed;
                if (room > 0) {
                    final int n = (int) Math.min(excess, room);
                    removed += db.delete(RecycleBinDb.T_RAW, "_id IN (SELECT _id FROM "
                            + RecycleBinDb.T_RAW + " ORDER BY recycle_date, _id LIMIT " + n + ")",
                            null);
                    if (userMax <= 0 || userMax > RecycleLimits.HARD_MAX_ITEMS) {
                        Log.w(TAG, "recycle bin over hard cap " + RecycleLimits.HARD_MAX_ITEMS
                                + ", purged " + n + " oldest items");
                    }
                }
                more = more || excess > room;
            }

            if (removed > 0) {
                notifyBinChanged();
            }
            if (more) {
                schedulePurge(1000);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "purge failed", e);
        }
    }
}
