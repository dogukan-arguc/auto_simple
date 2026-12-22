package io.github.autosimple.probe;

import android.app.Activity;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Three pages of plain text, sized so each can be photographed. */
public final class ProbeActivity extends Activity {
    private interface Report { String get(); }

    private TextView output;
    /** Increases on every tap, so a slow result cannot overwrite a newer page. */
    private int request;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setFitsSystemWindows(true);
        LinearLayout tabs = new LinearLayout(this);
        final DeviceReport device = new DeviceReport(this);
        final PhoneTest phone = new PhoneTest(this);
        addTab(tabs, "1. Device", new Report() { public String get() { return device.device(); } });
        addTab(tabs, "2. Wireless", new Report() { public String get() { return device.wireless(); } });
        addTab(tabs, "3. Phone test", new Report() { public String get() { return phone.run(); } });
        root.addView(tabs);

        output = new TextView(this);
        output.setTypeface(Typeface.MONOSPACE);
        output.setTextSize(14);
        output.setTextIsSelectable(true);
        output.setPadding(16, 8, 16, 8);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(output);
        root.addView(scroll);
        setContentView(root);
        tabs.getChildAt(0).performClick();
    }

    private void addTab(LinearLayout tabs, String label, final Report report) {
        Button button = new Button(this);
        button.setText(label);
        button.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { show(report); }
        });
        tabs.addView(button, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
    }

    private void show(final Report report) {
        final int id = ++request;
        output.setText("Working...");
        new Thread(new Runnable() {
            public void run() {
                String text;
                try {
                    text = report.get();
                } catch (Throwable t) {
                    text = "FAILED: " + t;
                }
                final String result = text;
                runOnUiThread(new Runnable() {
                    public void run() { if (id == request) output.setText(result); }
                });
            }
        }, "probe").start();
    }
}
