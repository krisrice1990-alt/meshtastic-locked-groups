package com.meshmessenger.app;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/* loaded from: classes.dex */
public class CrashActivity extends Activity {
    @Override // android.app.Activity
    protected void onCreate(Bundle bundle) {
        super.onCreate(bundle);
        LinearLayout linearLayout = new LinearLayout(this);
        linearLayout.setOrientation(1);
        linearLayout.setBackgroundColor(Color.rgb(16, 20, 24));
        int i = (int) (getResources().getDisplayMetrics().density * 16.0f);
        linearLayout.setPadding(i, i, i, i);
        TextView textView = new TextView(this);
        textView.setText("Mesh Messenger hit a problem");
        textView.setTextColor(-1);
        textView.setTextSize(20.0f);
        linearLayout.addView(textView);
        TextView textView2 = new TextView(this);
        textView2.setText("Take a screenshot of this and send it to whoever gave you the app.\n\n" + getIntent().getStringExtra("error"));
        textView2.setTextColor(Color.rgb(Direct.MAX_BYTES, 210, 218));
        textView2.setTextSize(12.0f);
        ScrollView scrollView = new ScrollView(this);
        scrollView.addView(textView2);
        linearLayout.addView(scrollView, new LinearLayout.LayoutParams(-1, 0, 1.0f));
        Button button = new Button(this);
        button.setText("Close");
        button.setOnClickListener(new View.OnClickListener() { // from class: com.meshmessenger.app.CrashActivity.1
            @Override // android.view.View.OnClickListener
            public final void onClick(View view) {
                CrashActivity.this.lambda$onCreate$0(view);
            }
        });
        linearLayout.addView(button);
        setContentView(linearLayout);
    }

    public void lambda$onCreate$0(View view) {
        finish();
    }
}
