package com.zoffl.mybot;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import java.util.ArrayList;
import java.util.Collections;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

public class IntentProbeActivity extends Activity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent intent = getIntent();
        try {
            JSONObject received = new JSONObject();
            received.put("action", intent.getAction());
            received.put("data", intent.getDataString());
            received.put("type", intent.getType());
            ArrayList<String> categories = new ArrayList<>();
            if (intent.getCategories() != null) categories.addAll(intent.getCategories());
            Collections.sort(categories);
            received.put("categories", new JSONArray(categories));
            JSONObject extras = new JSONObject();
            Bundle values = intent.getExtras();
            if (values != null) {
                for (String key : values.keySet()) {
                    Object value = values.get(key);
                    extras.put(key, new JSONObject()
                        .put("type", value == null ? "null" : value.getClass().getSimpleName())
                        .put("value", value == null ? JSONObject.NULL : value));
                }
            }
            received.put("extras", extras);
            sendBroadcast(new Intent(intent.getStringExtra("replyAction"))
                .setPackage(intent.getStringExtra("replyPackage"))
                .putExtra("received", received.toString()));
            finish();
        } catch (JSONException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
