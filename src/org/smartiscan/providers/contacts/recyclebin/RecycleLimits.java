/*
 * Smartiscan: contacts recycle bin (P2.2). Hard limits for everything that comes from outside
 * (calling apps' data rows, photos, row counts, request sizes). See HOOKS.md.
 */
package org.smartiscan.providers.contacts.recyclebin;

final class RecycleLimits {
    private RecycleLimits() {}

    /** Data rows kept per snapshot; extra rows are dropped and the item is flagged truncated. */
    static final int MAX_DATA_ROWS_PER_ITEM = 1000;
    /** Characters kept per text column; longer values are cut and the item is flagged truncated. */
    static final int MAX_TEXT_CHARS = 64 * 1024;
    /** Photo thumbnail (data15 of a photo row); larger is dropped, item flagged photo_skipped. */
    static final int MAX_THUMBNAIL_BYTES = 256 * 1024;
    /** Original photo file copied from the PhotoStore; larger is dropped, item flagged photo_skipped. */
    static final int MAX_FULL_PHOTO_BYTES = 2 * 1024 * 1024;
    /** No original photo is copied when free space on the data partition is below this. */
    static final long MIN_FREE_BYTES_FOR_FULL_PHOTO = 50L * 1024 * 1024;
    /** Hard upper bound of items in the bin; older items beyond it are purged (with a Log.w). */
    static final int HARD_MAX_ITEMS = 10000;
    /** Max items removed per purge run (the run reschedules itself when more remain). */
    static final int PURGE_BATCH = 500;
    /** Max ids / values in one IN (...) list of a delete or data query on the provider. */
    static final int MAX_IDS_PER_REQUEST = 400;
}
