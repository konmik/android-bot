package com.zoffl.mybot;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

public class HiddenLaunchActivity extends Activity {
    private int count;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        count = state == null ? 0 : state.getInt("count");
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(40, 120, 40, 40);
        TextView title = new TextView(this);
        title.setText("Hidden launch fixture");
        EditText note = new EditText(this);
        note.setId(1001);
        note.setContentDescription("Hidden note");
        note.setSingleLine(true);
        TextView counter = new TextView(this);
        counter.setText("Count " + count);
        Button increment = new Button(this);
        increment.setAllCaps(false);
        increment.setText("Increment");
        increment.setOnClickListener(view -> counter.setText("Count " + ++count));
        layout.addView(title);
        layout.addView(note);
        layout.addView(counter);
        layout.addView(increment);
        setContentView(layout);
    }

    @Override
    public void onSaveInstanceState(Bundle state) {
        state.putInt("count", count);
        super.onSaveInstanceState(state);
    }
}
