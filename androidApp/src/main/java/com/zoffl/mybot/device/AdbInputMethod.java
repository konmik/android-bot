package com.zoffl.mybot.device;

import android.inputmethodservice.InputMethodService;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;

public final class AdbInputMethod extends InputMethodService {
    static volatile AdbInputMethod active;
    static final java.util.concurrent.atomic.AtomicLong generation = new java.util.concurrent.atomic.AtomicLong();
    private long session;
    @Override public void onCreate() { super.onCreate(); active = this; }
    @Override public void onDestroy() { if (active == this) active = null; super.onDestroy(); }
    @Override public void onStartInput(EditorInfo info, boolean restarting) { super.onStartInput(info, restarting); session = generation.incrementAndGet(); active = this; }
    @Override public void onFinishInput() { session = generation.incrementAndGet(); super.onFinishInput(); }
    @Override public android.view.View onCreateInputView() { android.widget.TextView view = new android.widget.TextView(this); view.setMinimumHeight(1); return view; }
    @Override public boolean onEvaluateInputViewShown() { super.onEvaluateInputViewShown(); return true; }
    android.os.Bundle apply(android.os.Bundle args) {
        android.os.Bundle result = new android.os.Bundle();
        InputConnection connection = getCurrentInputConnection();
        EditorInfo info = getCurrentInputEditorInfo();
        android.view.Display display = getDisplay();
        if (!getCurrentInputStarted() || connection == null || info == null || info.inputType == 0 || !java.util.Objects.equals(info.packageName, args.getString("package")) || display == null || display.getDisplayId() != args.getInt("displayId")) {
            result.putString("error", "not_found");
            result.putBoolean("inputStarted", getCurrentInputStarted());
            result.putBoolean("hasConnection", connection != null);
            result.putInt("inputType", info == null ? 0 : info.inputType);
            result.putString("package", info == null ? null : info.packageName);
            result.putInt("displayId", display == null ? -1 : display.getDisplayId());
            return result;
        }
        String operation = args.getString("operation");
        long expected = args.getLong("session", -1);
        if (expected != -1 && expected != session) { result.putString("error", "stale_input"); return result; }
        if ("session".equals(operation)) { result.putLong("session", session); return result; }
        boolean performed = false;
        if ("type".equals(operation)) {
            ExtractedText before = connection.getExtractedText(new ExtractedTextRequest(), 0);
            if (before == null) { result.putString("error", "stale_input"); return result; }
            if (before.text != null && before.startOffset == 0 && before.partialStartOffset < 0) {
                String value = args.getString("value", "");
                if (connection.replaceText(0, before.text.length(), value, 1, null)) {
                    ExtractedText after = connection.getExtractedText(new ExtractedTextRequest(), 0);
                    if (after == null) { result.putString("error", "stale_input"); return result; }
                    performed = after.startOffset == 0 && after.partialStartOffset < 0 &&
                        android.text.TextUtils.equals(value, after.text);
                }
            }
        } else if ("editor-action".equals(operation)) {
            int action = info.actionId != 0 ? info.actionId : info.imeOptions & EditorInfo.IME_MASK_ACTION;
            performed = connection.performEditorAction(action);
        }
        if (!performed) result.putString("error", "action_failed");
        return result;
    }
}
