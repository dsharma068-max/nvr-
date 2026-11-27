package com.camnvr.app;

import android.content.Context;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Small helpers for building the screens in code. */
final class Ui {
    private Ui() { }
    static LinearLayout column(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * c.getResources().getDisplayMetrics().density);
        l.setPadding(pad, pad, pad, pad);
        return l;
    }
    static TextView text(Context c, LinearLayout parent, String s) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setPadding(0, 12, 0, 12);
        parent.addView(t);
        return t;
    }
    static Button button(Context c, LinearLayout parent, String label, Runnable action) {
        Button b = new Button(c);
        b.setText(label);
        b.setOnClickListener(v -> action.run());
        parent.addView(b);
        return b;
    }
    static EditText field(Context c, LinearLayout parent, String label, String value, int inputType) {
        text(c, parent, label);
        EditText e = new EditText(c);
        e.setInputType(inputType);
        e.setText(value);
        parent.addView(e);
        return e;
    }
}
