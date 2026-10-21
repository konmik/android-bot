package com.zoffl.mybot;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.view.inputmethod.EditorInfo;

public final class AdbControlActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setFocusableInTouchMode(true);
        layout.requestFocus();
        layout.setPadding(40, 100, 40, 40);
        layout.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets bars = insets.getInsets(android.view.WindowInsets.Type.systemBars());
            view.setPadding(40 + bars.left, 100 + bars.top, 40 + bars.right, 40 + bars.bottom);
            return insets;
        });
        EditText input = new EditText(this);
        input.setContentDescription("ADB editor");
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        TextView result = new TextView(this);
        result.setText("No editor action");
        input.setOnEditorActionListener((view, action, event) -> { result.setText("Editor action " + action); return true; });
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText("Tap target");
        TextView count = new TextView(this);
        count.setText("Taps 0");
        int[] taps = {0};
        button.setOnClickListener(view -> count.setText("Taps " + ++taps[0]));
        button.setOnLongClickListener(view -> { count.setText("Held"); return true; });
        layout.addView(input);
        layout.addView(result);
        layout.addView(button);
        layout.addView(count);
        setContentView(layout);
    }
}
