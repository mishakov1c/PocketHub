package dev.mishakov.pockethub.offlinetest;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Bundle;
import org.json.JSONArray;
import org.json.JSONObject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.UUID;

// Test-only Android instrumentation. Never packaged into or shipped with PocketHub.
public final class OfflineUpgrade extends Instrumentation {
    private static final String PACKAGE = "dev.mishakov.pockethub.release";
    private static final String MODEL = "dev.mishakov.pockethub.model.";
    private static final String SYNC = "dev.mishakov.pockethub.sync.";
    private static final String SPACE = "59f25dde-820c-4d78-8195-44203304d263";
    private static final String FOLDER = "https://pockethub-offline.invalid/synthetic/";
    private static final String USER = "offline-fixture";
    private static final String PASSWORD = "synthetic-not-a-credential";
    private static final String COLLECTION = "reminder_occurrences";
    private static final LocalDateTime SLOT = LocalDateTime.of(2025, 2, 3, 10, 0);
    private static final LocalDateTime OPEN_SLOT = LocalDateTime.of(2030, 2, 4, 10, 0);
    private static final String TITLE = "CIReminderBeforeUpdate";
    private static final String INBOX_ID = "ci-inbox-beta2";
    private static final String INBOX_EPOCH = "73311111-1111-4111-8111-111111111111";
    private static final String INBOX_HOLD = "inbox-hold:reminders:" + INBOX_ID;
    private Bundle args;

    @Override public void onCreate(Bundle args) {
        this.args = args;
        super.onCreate(args);
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            Context target = getTargetContext();
            require(PACKAGE.equals(target.getPackageName()), "wrong target");
            String mode = args.getString("mode");
            require("seed".equals(mode) || "verify".equals(mode), "invalid test stage");
            String previous = args.getString("previousCode");
            require(previous != null && previous.matches("[0-9]+"), "expected source versionCode missing");
            result.putString("ph_offline_snapshot", exercise(target, "seed".equals(mode), Integer.parseInt(previous)));
            finish(Activity.RESULT_OK, result);
        } catch (Throwable failure) {
            result.putString("stream", "Offline preservation failed: " + failure.getClass().getSimpleName()
                    + ": " + (failure instanceof AssertionError ? failure.getMessage() : "inspect stage and schema"));
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static String exercise(Context target, boolean seed, int previousCode) throws Exception {
        ClassLoader loader = target.getClassLoader();
        Class<?> sourceType = loader.loadClass(SYNC + "AndroidSyncConfigSource");
        Class<?> configType = loader.loadClass(SYNC + "SyncConfig");
        Class<?> providerType = loader.loadClass(SYNC + "SyncProvider");
        Object source = sourceType.getConstructor(Context.class).newInstance(target);
        Object webdav = Enum.valueOf((Class) providerType, "WEBDAV");
        Object expected = configType.getConstructor(providerType, String.class, String.class, String.class)
                .newInstance(webdav, FOLDER, USER, PASSWORD);
        if (seed) {
            require(sourceType.getMethod("load").invoke(source) == null, "fixture is not fresh");
            sourceType.getMethod("save", configType).invoke(source, expected);
        }
        require(expected.equals(sourceType.getMethod("load").invoke(source)), "saved profile or its Keystore key was lost");
        Object revision = sourceType.getMethod("credentialRevision", boolean.class).invoke(source, false);
        require(revision instanceof String && UUID.fromString((String) revision).toString().equals(revision), "binding revision absent");
        Class<?> dates = loader.loadClass(MODEL + "ReminderDates");
        String slot = (String) dates.getMethod("formatStorage", LocalDateTime.class)
                .invoke(dates.getField("INSTANCE").get(null), SLOT);
        try (SQLiteDatabase db = SQLiteDatabase.openDatabase(target.getDatabasePath("pockethub-reminders.db").getPath(),
                null, seed ? SQLiteDatabase.OPEN_READWRITE : SQLiteDatabase.OPEN_READONLY)) {
            if (seed) db.beginTransaction();
            try {
                // REM-002 must perform the real v11 -> v12 migration without changing
                // the interpretation or identity of any existing scheduled reminder.
                long versionCode = target.getPackageManager().getPackageInfo(PACKAGE, 0).getLongVersionCode();
                require(seed ? versionCode == previousCode : versionCode > previousCode,
                        "unexpected source or destination package versionCode");
                if (seed && previousCode >= 61 && previousCode < 64) require(db.getVersion() == 11, "expected old Room schema 11");
                if (seed && previousCode >= 64) require(db.getVersion() == 12, "expected Inbox Room schema 12");
                // Verification must use the source version's required fixture,
                // not infer from rows that a faulty migration might have lost.
                boolean inboxFixture = previousCode >= 64;
                if (!seed && versionCode >= 64) {
                    require(db.getVersion() == 12, "expected migrated Room schema 12");
                    require(rows(db, "SELECT id FROM reminders WHERE id <> ? AND (kind <> 'scheduled' OR dueLocal IS NULL OR inboxRank IS NOT NULL OR scheduleEpoch IS NOT NULL)", INBOX_ID).length() == 0,
                            "legacy scheduled reminder metadata changed");
                    require(rows(db, "SELECT id FROM reminder_occurrences WHERE scheduleEpoch IS NOT NULL").length() == 0,
                            "legacy occurrence generation changed");
                }
                JSONArray series = rows(db, "SELECT id, title, dueLocal, repeat FROM reminders WHERE title=?", TITLE);
                String seriesId = only(series, "original reminder").getString(0);
                Class<?> identity = loader.loadClass(MODEL + "ReminderOccurrenceIdentity");
                String id = (String) identity.getMethod("id", String.class, LocalDateTime.class)
                        .invoke(identity.getField("INSTANCE").get(null), seriesId, SLOT);
                String payload = new JSONObject().put("id", id).put("seriesId", seriesId).put("originalSlot", slot)
                        .put("state", "completed").put("effectiveLocal", slot).put("changedLocal", slot).toString();
                String openSlot = (String) dates.getMethod("formatStorage", LocalDateTime.class)
                        .invoke(dates.getField("INSTANCE").get(null), OPEN_SLOT);
                String movedSlot = (String) dates.getMethod("formatStorage", LocalDateTime.class)
                        .invoke(dates.getField("INSTANCE").get(null), OPEN_SLOT.plusHours(2));
                String openId = (String) identity.getMethod("id", String.class, LocalDateTime.class)
                        .invoke(identity.getField("INSTANCE").get(null), seriesId, OPEN_SLOT);
                String openPayload = new JSONObject().put("id", openId).put("seriesId", seriesId).put("originalSlot", openSlot)
                        .put("state", "moved").put("effectiveLocal", movedSlot).put("changedLocal", openSlot).toString();
                if (seed) {
                    JSONArray clock = rows(db, "SELECT deviceId,counter FROM sync_clock WHERE id=1");
                    JSONArray value = only(clock, "actual local sync clock");
                    String device = value.getString(0);
                    long counter = value.getLong(1) + 1;
                    db.execSQL("UPDATE sync_clock SET counter=? WHERE id=1", new Object[]{counter + 1});
                    db.execSQL("INSERT INTO sync_connection(id,spaceId) VALUES(1,?)", new Object[]{SPACE});
                    db.execSQL("INSERT INTO reminder_occurrences(id,seriesId,originalSlot,state,effectiveLocal,changedLocal) VALUES(?,?,?,?,?,?)",
                            new Object[]{id,seriesId,slot,"completed",slot,slot});
                    db.execSQL("INSERT INTO sync_records(collection,recordId,counter,deviceId,payload,schemaVersion) VALUES(?,?,?,?,?,1)",
                            new Object[]{COLLECTION,id,counter,device,payload});
                    db.execSQL("INSERT INTO sync_outbox(deviceId,counter,collection,recordId,payload,schemaVersion) VALUES(?,?,?,?,?,1)",
                            new Object[]{device,counter,COLLECTION,id,payload});
                    db.execSQL("INSERT INTO reminder_occurrences(id,seriesId,originalSlot,state,effectiveLocal,changedLocal) VALUES(?,?,?,?,?,?)",
                            new Object[]{openId,seriesId,openSlot,"moved",movedSlot,openSlot});
                    db.execSQL("INSERT INTO sync_records(collection,recordId,counter,deviceId,payload,schemaVersion) VALUES(?,?,?,?,?,1)",
                            new Object[]{COLLECTION,openId,counter+1,device,openPayload});
                    db.execSQL("INSERT INTO sync_outbox(deviceId,counter,collection,recordId,payload,schemaVersion) VALUES(?,?,?,?,?,1)",
                            new Object[]{device,counter+1,COLLECTION,openId,openPayload});
                    if (inboxFixture) {
                        long rank = 2048L, inboxRevision = counter + 2;
                        String stamp = inboxRevision + ":" + java.util.Base64.getEncoder().encodeToString(device.getBytes(StandardCharsets.UTF_8));
                        String inboxPayload = new JSONObject().put("id",INBOX_ID).put("title","CI Inbox before update").put("dueLocal",JSONObject.NULL)
                                .put("repeat","once").put("active",true).put("repeatDay",JSONObject.NULL).put("repeatMonth",JSONObject.NULL)
                                .put("hourInterval",JSONObject.NULL).put("repeatWeekdays",JSONObject.NULL).put("quietStartHour",JSONObject.NULL)
                                .put("quietEndHour",JSONObject.NULL).put("kind","inbox").put("inboxRank",Long.toString(rank))
                                .put("scheduleEpoch",INBOX_EPOCH).put("rankRevision",stamp).put("fieldRevisions",stamp+";"+stamp+";"+stamp).toString();
                        db.execSQL("INSERT INTO reminders(id,title,dueLocal,repeat,active,explicitlyActive,kind,inboxRank,scheduleEpoch) VALUES(?,?,NULL,'once',1,1,'inbox',?,?)",
                                new Object[]{INBOX_ID,"CI Inbox before update",rank,INBOX_EPOCH});
                        db.execSQL("INSERT INTO sync_records(collection,recordId,counter,deviceId,payload,schemaVersion) VALUES('reminders',?,?,?,?,2)",
                                new Object[]{INBOX_ID,inboxRevision,device,inboxPayload});
                        db.execSQL("INSERT INTO sync_outbox(deviceId,counter,collection,recordId,payload,schemaVersion) VALUES(?,?,'reminders',?,?,2)",
                                new Object[]{device,inboxRevision,INBOX_ID,inboxPayload});
                        db.execSQL("INSERT INTO sync_records(collection,recordId,counter,deviceId,payload,schemaVersion) VALUES('local_snapshot_v2',?,?,?,NULL,3)",
                                new Object[]{INBOX_HOLD,inboxRevision,device});
                        db.execSQL("UPDATE sync_clock SET counter=? WHERE id=1",new Object[]{inboxRevision});
                    }
                }
                require(SPACE.equals(only(rows(db, "SELECT spaceId FROM sync_connection WHERE id=1"), "space").getString(0)),
                        "wrong cloud space");
                JSONArray history = only(rows(db, "SELECT id,seriesId,originalSlot,state,effectiveLocal,deliveredLocal,baseCounter,baseDevice,changedLocal,localAudit FROM reminder_occurrences WHERE id=?", id), "history");
                require("completed".equals(history.getString(3)) && slot.equals(history.getString(2)), "wrong local history");
                JSONArray queue = rows(db, "SELECT deviceId,counter,collection,recordId,payload,schemaVersion FROM sync_outbox ORDER BY deviceId,counter");
                JSONArray event = only(rows(db, "SELECT deviceId,counter,collection,recordId,payload,schemaVersion FROM sync_outbox WHERE collection=? AND recordId=?", COLLECTION,id), "pending completion");
                JSONArray record = only(rows(db, "SELECT deviceId,counter,collection,recordId,payload,schemaVersion FROM sync_records WHERE collection=? AND recordId=?", COLLECTION,id), "revision");
                require(payload.equals(event.getString(4)) && event.toString().equals(record.toString()), "pending revision was changed");
                JSONArray openOccurrence = only(rows(db, "SELECT id,seriesId,originalSlot,state,effectiveLocal,deliveredLocal,baseCounter,baseDevice,changedLocal,localAudit FROM reminder_occurrences WHERE id=?", openId), "current moved occurrence");
                require("moved".equals(openOccurrence.getString(3)) && movedSlot.equals(openOccurrence.getString(4)), "current occurrence changed");
                JSONArray openEvent = only(rows(db, "SELECT deviceId,counter,collection,recordId,payload,schemaVersion FROM sync_outbox WHERE collection=? AND recordId=?", COLLECTION,openId), "pending move");
                JSONArray openRecord = only(rows(db, "SELECT deviceId,counter,collection,recordId,payload,schemaVersion FROM sync_records WHERE collection=? AND recordId=?", COLLECTION,openId), "move revision");
                require(openPayload.equals(openEvent.getString(4)) && openEvent.toString().equals(openRecord.toString()), "pending move revision changed");
                JSONArray inbox = new JSONArray();
                if (inboxFixture) {
                    JSONArray reminder = only(rows(db,"SELECT id,title,dueLocal,repeat,active,explicitlyActive,kind,inboxRank,scheduleEpoch FROM reminders WHERE id=?",INBOX_ID),"existing inbox");
                    require(reminder.isNull(2) && "inbox".equals(reminder.getString(6)) && "2048".equals(reminder.getString(7)) && INBOX_EPOCH.equals(reminder.getString(8)),"Inbox schedule or rank changed");
                    JSONArray queued = only(rows(db,"SELECT deviceId,counter,collection,recordId,payload,schemaVersion FROM sync_outbox WHERE collection='reminders' AND recordId=?",INBOX_ID),"held Inbox outbox");
                    JSONArray stored = only(rows(db,"SELECT deviceId,counter,collection,recordId,payload,schemaVersion FROM sync_records WHERE collection='reminders' AND recordId=?",INBOX_ID),"Inbox journal");
                    require(queued.toString().equals(stored.toString()) && "2".equals(queued.getString(5)), "Inbox revision changed");
                    JSONArray held = only(rows(db,"SELECT recordId,counter,deviceId,payload,schemaVersion FROM sync_records WHERE collection='local_snapshot_v2'"),"Inbox hold only");
                    require(INBOX_HOLD.equals(held.getString(0)) && held.getString(1).equals(queued.getString(1)) && held.getString(2).equals(queued.getString(0)) && held.isNull(3) && "3".equals(held.getString(4)),"Inbox hold changed");
                    inbox.put(reminder).put(queued).put(stored).put(held);
                } else {
                    require(rows(db,"SELECT recordId FROM sync_records WHERE collection='local_snapshot_v2'").length() == 0, "migration started without confirmation");
                }
                JSONArray clock = rows(db, "SELECT deviceId,counter FROM sync_clock WHERE id=1");
                JSONArray state = new JSONArray().put(SPACE).put(revision).put(series).put(history).put(queue).put(record).put(openOccurrence).put(openEvent).put(openRecord).put(clock);
                if (inboxFixture) state.put(inbox);
                String snapshot = state.toString();
                if (seed) db.setTransactionSuccessful();
                byte[] hash = MessageDigest.getInstance("SHA-256").digest(snapshot.getBytes(StandardCharsets.UTF_8));
                StringBuilder result = new StringBuilder();
                for (byte part : hash) result.append(String.format(java.util.Locale.ROOT, "%02x", part & 255));
                return result.toString();
            } finally {
                if (seed) db.endTransaction();
            }
        }
    }
    private static JSONArray rows(SQLiteDatabase db, String sql, String... args) throws Exception {
        JSONArray result = new JSONArray();
        try (Cursor cursor = db.rawQuery(sql, args)) {
            while (cursor.moveToNext()) {
                JSONArray row = new JSONArray();
                for (int i = 0; i < cursor.getColumnCount(); i++)
                    row.put(cursor.isNull(i) ? JSONObject.NULL : cursor.getString(i));
                result.put(row);
            }
        }
        return result;
    }
    private static JSONArray only(JSONArray rows, String name) throws Exception {
        require(rows.length() == 1, name + " missing or duplicated");
        return rows.getJSONArray(0);
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
