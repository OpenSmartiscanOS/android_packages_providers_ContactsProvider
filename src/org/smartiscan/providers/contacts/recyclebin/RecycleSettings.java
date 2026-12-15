/*
 * Smartiscan: contacts recycle bin (P2.2). In-process cache of the Settings.Secure switches,
 * refreshed by a ContentObserver, so the delete hook never does IPC.
 */
package org.smartiscan.providers.contacts.recyclebin;

import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.provider.Settings;

final class RecycleSettings {
    static final String KEY_ENABLED = "smartiscan_contacts_recycle_bin";            // default 1
    static final String KEY_SYNC = "smartiscan_contacts_recycle_sync";              // default 0
    static final String KEY_ALL = "smartiscan_contacts_recycle_all";                // default 0
    static final String KEY_RETENTION_DAYS = "smartiscan_contacts_recycle_retention_days"; // 0
    static final String KEY_MAX_ITEMS = "smartiscan_contacts_recycle_max_items";    // 0

    private static final String[] KEYS = {
        KEY_ENABLED, KEY_SYNC, KEY_ALL, KEY_RETENTION_DAYS, KEY_MAX_ITEMS
    };

    static volatile boolean enabled = true;
    static volatile boolean sync = false;
    static volatile boolean all = false;
    static volatile int retentionDays = 0;
    static volatile int maxItems = 0;

    private static boolean sInitialized;

    /** Reads the values once and registers the observer. Idempotent. */
    static synchronized void init(Context context, Handler handler) {
        if (sInitialized) {
            return;
        }
        sInitialized = true;
        final ContentResolver cr = context.getContentResolver();
        load(cr);
        final ContentObserver observer = new ContentObserver(handler) {
            @Override
            public void onChange(boolean selfChange, Uri uri) {
                load(cr);
                RecycleNotifier.onSettingsChanged();
            }
        };
        for (String key : KEYS) {
            cr.registerContentObserver(Settings.Secure.getUriFor(key), false, observer);
        }
    }

    static synchronized boolean isInitialized() {
        return sInitialized;
    }

    private static void load(ContentResolver cr) {
        enabled = Settings.Secure.getInt(cr, KEY_ENABLED, 1) != 0;
        sync = Settings.Secure.getInt(cr, KEY_SYNC, 0) != 0;
        all = Settings.Secure.getInt(cr, KEY_ALL, 0) != 0;
        retentionDays = Math.max(0, Settings.Secure.getInt(cr, KEY_RETENTION_DAYS, 0));
        maxItems = Math.max(0, Settings.Secure.getInt(cr, KEY_MAX_ITEMS, 0));
    }
}
