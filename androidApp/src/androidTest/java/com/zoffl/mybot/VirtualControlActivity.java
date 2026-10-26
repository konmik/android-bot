package com.zoffl.mybot;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;

public final class VirtualControlActivity extends Activity {
    private EditText input;
    private Button button;
    private int taps;
    private int edits;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(40, 160, 40, 40);
        layout.setFocusableInTouchMode(true);
        layout.requestFocus();
        input = new EditText(this);
        input.setSingleLine(true);
        input.setImeOptions(EditorInfo.IME_ACTION_DONE);
        input.setHint("Virtual input");
        button = new Button(this);
        button.setText("Tap target");
        button.setOnClickListener(view -> { taps++; report(); });
        input.setOnEditorActionListener((view, action, event) -> { edits++; report(); return true; });
        input.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence text, int start, int count, int after) { }
            public void onTextChanged(CharSequence text, int start, int before, int count) { }
            public void afterTextChanged(Editable text) { report(); }
        });
        layout.addView(input);
        layout.addView(button);
        setContentView(layout);
        layout.getViewTreeObserver().addOnGlobalLayoutListener(this::report);
    }

    private void report() {
        int[] field = new int[2];
        int[] tap = new int[2];
        input.getLocationOnScreen(field);
        button.getLocationOnScreen(tap);
        sendBroadcast(new Intent(getIntent().getStringExtra("replyAction"))
            .setPackage(getIntent().getStringExtra("replyPackage"))
            .putExtra("displayId", getDisplay().getDisplayId())
            .putExtra("inputX", field[0] + input.getWidth() / 2).putExtra("inputY", field[1] + input.getHeight() / 2)
            .putExtra("tapX", tap[0] + button.getWidth() / 2).putExtra("tapY", tap[1] + button.getHeight() / 2)
            .putExtra("text", input.getText().toString()).putExtra("taps", taps).putExtra("edits", edits));
    }
}
