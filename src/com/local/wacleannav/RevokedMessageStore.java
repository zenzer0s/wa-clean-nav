package com.local.wacleannav;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import de.robv.android.xposed.XposedBridge;

/**
 * Private SQLite store (wacleannav_revoked.db) for tracking revoked message IDs and timestamps.
 * Never opens or writes to WhatsApp's msgstore.db.
 */
final class RevokedMessageStore extends SQLiteOpenHelper {

    private static final String TAG = "[WACleanNav][RevokeDB] ";
    private static final String DB_NAME = "wacleannav_revoked.db";
    private static final int DB_VERSION = 1;
    private static final String TABLE = "revoked_messages";

    private static volatile RevokedMessageStore sInstance;

    private final ConcurrentHashMap<String, Long> cache = new ConcurrentHashMap<>();
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "wacleannav-revoke-db");
        t.setDaemon(true);
        return t;
    });

    private RevokedMessageStore(Context context) {
        super(context.getApplicationContext(), DB_NAME, null, DB_VERSION);
        preloadAsync();
    }

    static RevokedMessageStore getInstance(Context context) {
        RevokedMessageStore inst = sInstance;
        if (inst == null) {
            synchronized (RevokedMessageStore.class) {
                inst = sInstance;
                if (inst == null) {
                    inst = new RevokedMessageStore(context);
                    sInstance = inst;
                }
            }
        }
        return inst;
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE + " ("
                + "msg_id TEXT PRIMARY KEY NOT NULL, "
                + "chat_jid TEXT, "
                + "revoked_at INTEGER NOT NULL)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_revoked_at ON " + TABLE + " (revoked_at)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // v1 schema
    }

    private void preloadAsync() {
        ioExecutor.execute(() -> {
            try {
                SQLiteDatabase db = getReadableDatabase();
                try (Cursor c = db.query(TABLE, new String[]{"msg_id", "revoked_at"},
                        null, null, null, null, null)) {
                    int count = 0;
                    while (c.moveToNext()) {
                        String id = c.getString(0);
                        long ts = c.getLong(1);
                        if (id != null && !id.isEmpty()) {
                            cache.put(id, ts);
                            count++;
                        }
                    }
                    XposedBridge.log(TAG + "Preloaded " + count + " revoked message IDs");
                }
            } catch (Throwable t) {
                XposedBridge.log(TAG + "Preload failed: " + t);
            }
        });
    }

    /**
     * Records a revoked message ID in memory immediately and persists asynchronously.
     * Returns true if this message ID was newly added (not previously recorded).
     */
    boolean recordRevoked(final String msgId, final String chatJid, final long timestampMs) {
        if (msgId == null || msgId.isEmpty()) return false;
        Long prev = cache.putIfAbsent(msgId, timestampMs);
        if (prev != null) return false;

        ioExecutor.execute(() -> {
            try {
                SQLiteDatabase db = getWritableDatabase();
                ContentValues cv = new ContentValues(3);
                cv.put("msg_id", msgId);
                cv.put("chat_jid", chatJid != null ? chatJid : "");
                cv.put("revoked_at", timestampMs);
                db.insertWithOnConflict(TABLE, null, cv, SQLiteDatabase.CONFLICT_IGNORE);
            } catch (Throwable t) {
                XposedBridge.log(TAG + "Insert failed: " + t);
            }
        });
        return true;
    }

    /** O(1) lock-free lookup; returns revocation timestamp in ms, or 0 if not revoked. */
    long getRevokedTimestamp(String msgId) {
        if (msgId == null || msgId.isEmpty()) return 0L;
        Long ts = cache.get(msgId);
        return ts != null ? ts : 0L;
    }
}
