package com.zoffl.mybot;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.ComponentName;
import android.os.Bundle;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.view.inputmethod.EditorInfo;

public final class AdbControlActivity extends Activity {
    private TextView lifecycle;
    private int pauses;
    private int resumes;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (getIntent().getBooleanExtra("cleanup", false)) {
            ComponentName fixture = new ComponentName(this, AdbControlActivity.class);
            for (ActivityManager.AppTask task : getSystemService(ActivityManager.class).getAppTasks()) {
                if (fixture.equals(task.getTaskInfo().baseIntent.getComponent())) task.finishAndRemoveTask();
            }
            finishAndRemoveTask();
            return;
        }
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
        lifecycle = new TextView(this);
        lifecycle.setContentDescription("Activity lifecycle");
        layout.addView(lifecycle);
        Button openPopup = new Button(this);
        openPopup.setAllCaps(false);
        openPopup.setText("Open popup");
        openPopup.setOnClickListener(view -> {
            LinearLayout content = new LinearLayout(this);
            content.setOrientation(LinearLayout.VERTICAL);
            content.setPadding(40, 40, 40, 40);
            EditText editor = new EditText(this);
            editor.setContentDescription("Popup editor");
            editor.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE);
            editor.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
            Button close = new Button(this);
            close.setAllCaps(false);
            close.setText("Close popup");
            content.addView(editor);
            content.addView(close);
            android.widget.PopupWindow popup = new android.widget.PopupWindow(content, layout.getWidth() - 80, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, true);
            popup.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.WHITE));
            editor.setOnEditorActionListener((target, id, event) -> { result.setText("Popup action " + id); popup.dismiss(); return true; });
            close.setOnClickListener(target -> popup.dismiss());
            popup.showAtLocation(layout, android.view.Gravity.CENTER, 0, 0);
            editor.requestFocus();
        });
        layout.addView(openPopup);
        setContentView(layout);
    }

    @Override public void onResume() {
        super.onResume();
        resumes++;
        lifecycle.setText("Resumes " + resumes + " Pauses " + pauses);
    }

    @Override public void onPause() {
        pauses++;
        lifecycle.setText("Resumes " + resumes + " Pauses " + pauses);
        super.onPause();
    }
}
