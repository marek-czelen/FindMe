package com.cretorix.findme;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

final class LocationHistoryStore {

    private static final String PREFS = "location_history";
    private static final int MAX_ENTRIES = 5;

    private LocationHistoryStore() {
    }

    static void saveIncoming(Context context, String sender, TechnicalLocationSms.Data location) {
        if (sender == null || location == null
                || !Double.isFinite(location.lat) || !Double.isFinite(location.lon)
                || location.lat < -90d || location.lat > 90d
                || location.lon < -180d || location.lon > 180d) {
            return;
        }

        SharedPreferences preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        SharedPreferences.Editor editor = preferences.edit();
        String contactKey = "contact_" + LocationInboxStore.keyFor(sender) + "_";
        int count = Math.min(preferences.getInt(contactKey + "count", 0), MAX_ENTRIES);
        long timestamp = location.timestamp > 0L ? location.timestamp : System.currentTimeMillis();
        if (count > 0 && preferences.getLong(contactKey + "time_0", -1L) == timestamp
                && preferences.getString(contactKey + "latitude_0", "").equals(
                Double.toString(location.lat))
                && preferences.getString(contactKey + "longitude_0", "").equals(
                Double.toString(location.lon))) {
            return;
        }

        for (int index = Math.min(count, MAX_ENTRIES - 1); index > 0; index--) {
            copyEntry(preferences, editor, contactKey, index - 1, index);
        }
        editor.putString(contactKey + "latitude_0", Double.toString(location.lat))
                .putString(contactKey + "longitude_0", Double.toString(location.lon))
                .putLong(contactKey + "time_0", timestamp)
                .putInt(contactKey + "count", Math.min(count + 1, MAX_ENTRIES))
                .apply();
    }

    static List<Entry> getLatestFor(Context context, String contactPhone) {
        SharedPreferences preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String contactKey = "contact_" + LocationInboxStore.keyFor(contactPhone) + "_";
        int count = Math.min(preferences.getInt(contactKey + "count", 0), MAX_ENTRIES);
        List<Entry> entries = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            String latitude = preferences.getString(contactKey + "latitude_" + index, null);
            String longitude = preferences.getString(contactKey + "longitude_" + index, null);
            if (latitude == null || longitude == null) {
                continue;
            }
            entries.add(new Entry(
                    Double.parseDouble(latitude),
                    Double.parseDouble(longitude),
                    preferences.getLong(contactKey + "time_" + index, -1L)));
        }
        return Collections.unmodifiableList(entries);
    }

    private static void copyEntry(
            SharedPreferences preferences, SharedPreferences.Editor editor,
            String contactKey, int from, int to) {
        editor.putString(contactKey + "latitude_" + to,
                        preferences.getString(contactKey + "latitude_" + from, ""))
                .putString(contactKey + "longitude_" + to,
                        preferences.getString(contactKey + "longitude_" + from, ""))
                .putLong(contactKey + "time_" + to,
                        preferences.getLong(contactKey + "time_" + from, -1L));
    }

    static final class Entry {
        final double latitude;
        final double longitude;
        final long time;

        Entry(double latitude, double longitude, long time) {
            this.latitude = latitude;
            this.longitude = longitude;
            this.time = time;
        }
    }
}
