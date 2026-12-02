package com.cretorix.findme;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class LocationHistoryActivity extends AppCompatActivity {

    private final SimpleDateFormat dateFormat =
            new SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_location_history);
        View root = findViewById(R.id.locationHistoryRoot);
        int baseLeft = root.getPaddingLeft();
        int baseTop = root.getPaddingTop();
        int baseRight = root.getPaddingRight();
        int baseBottom = root.getPaddingBottom();
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            Insets systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            view.setPadding(
                    baseLeft + systemBars.left,
                    baseTop + systemBars.top,
                    baseRight + systemBars.right,
                    baseBottom + systemBars.bottom);
            return insets;
        });
        findViewById(R.id.historyBackButton).setOnClickListener(view -> finish());

        ConfigData config = new ConfigData(this);
        try {
            config.Load();
        } catch (IOException | ClassNotFoundException exception) {
            throw new RuntimeException("Could not load trusted contacts for location history", exception);
        }

        LinearLayout contactsContainer = findViewById(R.id.locationHistoryContacts);
        TextView emptyView = findViewById(R.id.locationHistoryEmpty);
        if (config.getContactList().isEmpty()) {
            emptyView.setText(R.string.location_history_no_contacts);
            emptyView.setVisibility(View.VISIBLE);
            return;
        }

        for (Contact contact : config.getContactList()) {
            addContactSection(contactsContainer, contact);
        }
    }

    private void addContactSection(LinearLayout container, Contact contact) {
        String phone = contact.getPhone();
        String name = contact.getName() == null || contact.getName().trim().isEmpty()
                ? phone : contact.getName();

        TextView heading = new TextView(this);
        heading.setText(name);
        heading.setTextColor(getColor(R.color.safe_on_background));
        heading.setTextSize(18f);
        heading.setTypeface(null, android.graphics.Typeface.BOLD);
        heading.setPadding(0, dp(16), 0, dp(8));
        container.addView(heading);

        List<LocationHistoryStore.Entry> entries = LocationHistoryStore.getLatestFor(this, phone);
        if (entries.isEmpty()) {
            TextView noLocations = new TextView(this);
            noLocations.setText(R.string.location_history_contact_empty);
            noLocations.setTextColor(getColor(R.color.safe_muted));
            noLocations.setTextSize(14f);
            noLocations.setPadding(dp(12), dp(10), dp(12), dp(10));
            container.addView(noLocations);
            return;
        }

        for (LocationHistoryStore.Entry entry : entries) {
            addLocationRow(container, entry);
        }
    }

    private void addLocationRow(LinearLayout container, LocationHistoryStore.Entry entry) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setBackgroundResource(R.drawable.rounded_corner);
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        row.setClickable(true);
        row.setFocusable(true);
        row.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
                getColor(R.color.safe_surface)));
        row.setContentDescription(getString(R.string.location_history_open_location,
                dateFormat.format(new Date(entry.time))));

        TextView timestamp = new TextView(this);
        timestamp.setText(dateFormat.format(new Date(entry.time)));
        timestamp.setTextColor(getColor(R.color.safe_on_surface));
        timestamp.setTextSize(15f);
        timestamp.setTypeface(null, android.graphics.Typeface.BOLD);
        row.addView(timestamp);

        TextView coordinates = new TextView(this);
        coordinates.setText(String.format(Locale.getDefault(), "%.6f, %.6f",
                entry.latitude, entry.longitude));
        coordinates.setTextColor(getColor(R.color.safe_muted));
        coordinates.setTextSize(14f);
        row.addView(coordinates);

        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = dp(8);
        container.addView(row, params);
        row.setOnClickListener(view -> showOnMap(entry));
    }

    private void showOnMap(LocationHistoryStore.Entry entry) {
        Intent intent = new Intent(this, MapActivity.class)
                .putExtra(MapActivity.EXTRA_LATITUDE, entry.latitude)
                .putExtra(MapActivity.EXTRA_LONGITUDE, entry.longitude)
                .putExtra(MapActivity.EXTRA_LOCATION_TIME, entry.time);
        startActivity(intent);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
