package com.mympc.remote;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity implements RemoteSupportService.StateListener {
    private static final int REQ_MEDIA_PROJECTION = 2001;
    private static final int REQ_NOTIF_PERM = 2002;

    private TextView tvStatusBadge;
    private TextView tvDeviceId;
    private TextView tvPin;
    private TextView tvAccStatus;
    private Button btnAccOpen;
    private TextView tvScreenStatus;
    private Switch swRequireApproval;
    private Button btnToggleService;
    private EditText etServerUrl;

    private AlertDialog approvalDialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        RemoteSupportService.setStateListener(this);
        refreshUi();
        checkIncomingApprovalIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        checkIncomingApprovalIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        RemoteSupportService.setStateListener(this);
        refreshUi();
        RemoteSupportService svc = RemoteSupportService.getInstance();
        if (svc != null) {
            svc.notifyStatusChanged();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (approvalDialog != null && approvalDialog.isShowing()) {
            approvalDialog.dismiss();
        }
    }

    private void checkIncomingApprovalIntent(Intent intent) {
        if (intent != null && intent.hasExtra("pending_tech")) {
            String tech = intent.getStringExtra("pending_tech");
            intent.removeExtra("pending_tech");
            if (tech != null) {
                showApprovalDialog(tech);
            }
        }
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private GradientDrawable roundedBg(int fillColor, int strokeColor, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fillColor);
        gd.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) {
            gd.setStroke(dp(1), strokeColor);
        }
        return gd;
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#0B1120"));
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(20), dp(16), dp(28));
        scroll.addView(root);

        // Header
        TextView title = new TextView(this);
        title.setText("MYM-PC Remote Support");
        title.setTextColor(Color.parseColor("#F8FAFC"));
        title.setTextSize(22);
        title.setTypeface(null, Typeface.BOLD);
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("အင်တာနက်မှတဆင့် PC ဖြင့် ဖုန်းအဝေးထိန်း စနစ်");
        subtitle.setTextColor(Color.parseColor("#94A3B8"));
        subtitle.setTextSize(13);
        subtitle.setPadding(0, dp(3), 0, dp(12));
        root.addView(subtitle);

        // Status pill
        tvStatusBadge = new TextView(this);
        tvStatusBadge.setText("● ရပ်ထားပါသည် (Ready to Start)");
        tvStatusBadge.setTextColor(Color.parseColor("#E2E8F0"));
        tvStatusBadge.setTextSize(13);
        tvStatusBadge.setTypeface(null, Typeface.BOLD);
        tvStatusBadge.setPadding(dp(14), dp(10), dp(14), dp(10));
        tvStatusBadge.setBackground(roundedBg(Color.parseColor("#1E293B"), Color.parseColor("#334155"), 12));
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        statusLp.bottomMargin = dp(14);
        root.addView(tvStatusBadge, statusLp);

        // Card 1: Device ID & PIN
        LinearLayout idCard = createCard(root);
        addSectionTitle(idCard, "🔑 ချိတ်ဆက်ရန် ID နှင့် PIN (PC တွင်ရိုက်ထည့်ပါ)");

        TextView idLabel = new TextView(this);
        idLabel.setText("Device ID");
        idLabel.setTextColor(Color.parseColor("#94A3B8"));
        idLabel.setTextSize(12);
        idCard.addView(idLabel);

        tvDeviceId = new TextView(this);
        tvDeviceId.setText(Config.formatDeviceId(Config.getDeviceId(this)));
        tvDeviceId.setTextColor(Color.parseColor("#38BDF8"));
        tvDeviceId.setTextSize(28);
        tvDeviceId.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tvDeviceId.setPadding(0, dp(2), 0, dp(10));
        idCard.addView(tvDeviceId);

        TextView pinLabel = new TextView(this);
        pinLabel.setText("6-Digit PIN (လျှို့ဝှက်ကုဒ်)");
        pinLabel.setTextColor(Color.parseColor("#94A3B8"));
        pinLabel.setTextSize(12);
        idCard.addView(pinLabel);

        tvPin = new TextView(this);
        tvPin.setText(Config.getPin(this));
        tvPin.setTextColor(Color.parseColor("#34D399"));
        tvPin.setTextSize(26);
        tvPin.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tvPin.setPadding(0, dp(2), 0, dp(12));
        idCard.addView(tvPin);

        LinearLayout idBtnRow = new LinearLayout(this);
        idBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        idCard.addView(idBtnRow);

        Button btnCopy = makeButton("📋 ID & PIN ကူးမည်", "#1E293B", "#38BDF8");
        btnCopy.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String txt = "MYM-PC Remote\nID: " + Config.formatDeviceId(Config.getDeviceId(MainActivity.this))
                        + "\nPIN: " + Config.getPin(MainActivity.this);
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("MYM-PC ID", txt));
                    Toast.makeText(MainActivity.this, "ID နှင့် PIN ကူးပြီးပါပြီ", Toast.LENGTH_SHORT).show();
                }
            }
        });
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp1.rightMargin = dp(8);
        idBtnRow.addView(btnCopy, lp1);

        Button btnNewPin = makeButton("🔄 PIN အသစ်ပြောင်း", "#1E293B", "#E2E8F0");
        btnNewPin.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String newPin = Config.regeneratePin(MainActivity.this);
                tvPin.setText(newPin);
                RemoteSupportService svc = RemoteSupportService.getInstance();
                if (svc != null) svc.syncPinAndSettings();
                Toast.makeText(MainActivity.this, "PIN အသစ်ပြောင်းပြီးပါပြီ: " + newPin, Toast.LENGTH_SHORT).show();
            }
        });
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        idBtnRow.addView(btnNewPin, lp2);

        // Main Start / Stop Button
        btnToggleService = makeButton("▶ စတင်ချိတ်ဆက်မည် (Start Remote Ready)", "#0284C7", "#FFFFFF");
        btnToggleService.setTextSize(15);
        btnToggleService.setPadding(dp(16), dp(14), dp(16), dp(14));
        btnToggleService.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (RemoteSupportService.isRunning()) {
                    Intent stop = new Intent(MainActivity.this, RemoteSupportService.class);
                    stop.setAction(RemoteSupportService.ACTION_STOP);
                    startService(stop);
                } else {
                    beginStartFlow();
                }
            }
        });
        LinearLayout.LayoutParams toggleLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        toggleLp.bottomMargin = dp(14);
        root.addView(btnToggleService, toggleLp);

        // Card 2: Permissions & Consent Settings
        LinearLayout permCard = createCard(root);
        addSectionTitle(permCard, "🛡️ ခွင့်ပြုချက်များ (Permissions)");

        // Accessibility row
        LinearLayout accRow = new LinearLayout(this);
        accRow.setOrientation(LinearLayout.HORIZONTAL);
        accRow.setGravity(Gravity.CENTER_VERTICAL);
        accRow.setPadding(0, dp(4), 0, dp(10));
        permCard.addView(accRow);

        LinearLayout accTextCol = new LinearLayout(this);
        accTextCol.setOrientation(LinearLayout.VERTICAL);
        TextView accTitle = new TextView(this);
        accTitle.setText("1. Touch ထိန်းချုပ်ခွင့် (Accessibility)");
        accTitle.setTextColor(Color.parseColor("#F1F5F9"));
        accTitle.setTextSize(14);
        accTitle.setTypeface(null, Typeface.BOLD);
        accTextCol.addView(accTitle);

        tvAccStatus = new TextView(this);
        tvAccStatus.setText("မဖွင့်ရသေးပါ — Touch နှိပ်နိုင်ရန် ဖွင့်ပါ");
        tvAccStatus.setTextColor(Color.parseColor("#FBBF24"));
        tvAccStatus.setTextSize(12);
        accTextCol.addView(tvAccStatus);
        accRow.addView(accTextCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        btnAccOpen = makeButton("ဖွင့်ရန်", "#0F172A", "#38BDF8");
        btnAccOpen.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Toast.makeText(MainActivity.this,
                        "Installed Apps ထဲမှ 'MYM-PC Remote' ကို ဖွင့်ပေးပါ", Toast.LENGTH_LONG).show();
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            }
        });
        accRow.addView(btnAccOpen);

        // Screen share status row
        TextView scrTitle = new TextView(this);
        scrTitle.setText("2. မျက်နှာပြင် မျှဝေခွင့် (Screen Share)");
        scrTitle.setTextColor(Color.parseColor("#F1F5F9"));
        scrTitle.setTextSize(14);
        scrTitle.setTypeface(null, Typeface.BOLD);
        permCard.addView(scrTitle);

        tvScreenStatus = new TextView(this);
        tvScreenStatus.setText("အပေါ်က 'စတင်ချိတ်ဆက်မည်' ကိုနှိပ်ပြီး Start now ပေးပါ");
        tvScreenStatus.setTextColor(Color.parseColor("#94A3B8"));
        tvScreenStatus.setTextSize(12);
        tvScreenStatus.setPadding(0, dp(2), 0, dp(12));
        permCard.addView(tvScreenStatus);

        // Consent switch
        swRequireApproval = new Switch(this);
        swRequireApproval.setText("PC ချိတ်တိုင်း ခွင့်ပြုချက်မေးမည် (Ask before connecting)");
        swRequireApproval.setTextColor(Color.parseColor("#E2E8F0"));
        swRequireApproval.setTextSize(13);
        swRequireApproval.setChecked(Config.isRequireApproval(this));
        swRequireApproval.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                Config.setRequireApproval(MainActivity.this, isChecked);
                RemoteSupportService svc = RemoteSupportService.getInstance();
                if (svc != null) svc.syncPinAndSettings();
            }
        });
        permCard.addView(swRequireApproval);

        // Card 3: Relay Server Settings
        LinearLayout srvCard = createCard(root);
        addSectionTitle(srvCard, "🌐 Internet Relay Server");

        etServerUrl = new EditText(this);
        etServerUrl.setText(Config.getServerUrl(this));
        etServerUrl.setTextColor(Color.parseColor("#E2E8F0"));
        etServerUrl.setHintTextColor(Color.parseColor("#64748B"));
        etServerUrl.setTextSize(12.5f);
        etServerUrl.setSingleLine(true);
        etServerUrl.setPadding(dp(12), dp(10), dp(12), dp(10));
        etServerUrl.setBackground(roundedBg(Color.parseColor("#0B1120"), Color.parseColor("#334155"), 9));
        LinearLayout.LayoutParams etLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        etLp.bottomMargin = dp(8);
        srvCard.addView(etServerUrl, etLp);

        Button btnSaveSrv = makeButton("Server လိပ်စာ သိမ်းမည်", "#1E293B", "#94A3B8");
        btnSaveSrv.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String url = etServerUrl.getText().toString().trim();
                Config.setServerUrl(MainActivity.this, url);
                etServerUrl.setText(Config.getServerUrl(MainActivity.this));
                Toast.makeText(MainActivity.this, "Server လိပ်စာ သိမ်းပြီးပါပြီ", Toast.LENGTH_SHORT).show();
            }
        });
        srvCard.addView(btnSaveSrv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        setContentView(scroll);
    }

    private LinearLayout createCard(LinearLayout parent) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(15), dp(14), dp(15), dp(14));
        card.setBackground(roundedBg(Color.parseColor("#111827"), Color.parseColor("#263449"), 14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(14);
        parent.addView(card, lp);
        return card;
    }

    private void addSectionTitle(LinearLayout card, String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#F1F5F9"));
        tv.setTextSize(14);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setPadding(0, 0, 0, dp(10));
        card.addView(tv);
    }

    private Button makeButton(String text, String bgHex, String fgHex) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.parseColor(fgHex));
        b.setTextSize(13);
        b.setTypeface(null, Typeface.BOLD);
        b.setBackground(roundedBg(Color.parseColor(bgHex), Color.parseColor("#334155"), 10));
        b.setPadding(dp(12), dp(10), dp(12), dp(10));
        return b;
    }

    private void beginStartFlow() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF_PERM);
                return;
            }
        }
        requestScreenCapture();
    }

    private void requestScreenCapture() {
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mpm == null) {
            Toast.makeText(this, "MediaProjection မရနိုင်ပါ", Toast.LENGTH_SHORT).show();
            return;
        }
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_NOTIF_PERM) {
            requestScreenCapture();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_MEDIA_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                Intent svcIntent = new Intent(this, RemoteSupportService.class);
                svcIntent.setAction(RemoteSupportService.ACTION_START);
                svcIntent.putExtra(RemoteSupportService.EXTRA_RESULT_CODE, resultCode);
                svcIntent.putExtra(RemoteSupportService.EXTRA_RESULT_DATA, data);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(svcIntent);
                } else {
                    startService(svcIntent);
                }
            } else {
                Toast.makeText(this, "Screen Share ခွင့်ပြုချက် လိုအပ်ပါသည်", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void refreshUi() {
        boolean accOn = RemoteAccessibilityService.isRunning();
        if (accOn) {
            tvAccStatus.setText("✓ ဖွင့်ထားပြီးပါပြီ (Touch ထိန်းချုပ်နိုင်ပြီ)");
            tvAccStatus.setTextColor(Color.parseColor("#34D399"));
            btnAccOpen.setText("ဖွင့်ပြီး ✓");
        } else {
            tvAccStatus.setText("⚠ မဖွင့်ရသေးပါ — Touch နှိပ်နိုင်ရန် ဖွင့်ပါ");
            tvAccStatus.setTextColor(Color.parseColor("#FBBF24"));
            btnAccOpen.setText("ဖွင့်ရန်");
        }

        boolean svcOn = RemoteSupportService.isRunning();
        if (svcOn) {
            tvScreenStatus.setText("✓ Screen Share အလုပ်လုပ်နေပါသည်");
            tvScreenStatus.setTextColor(Color.parseColor("#34D399"));
            btnToggleService.setText("⏹ ရပ်တန့်မည် (Stop Sharing)");
            btnToggleService.setBackground(roundedBg(Color.parseColor("#DC2626"), Color.parseColor("#EF4444"), 10));
        } else {
            tvScreenStatus.setText("အပေါ်က 'စတင်ချိတ်ဆက်မည်' ကိုနှိပ်ပြီး Start now ပေးပါ");
            tvScreenStatus.setTextColor(Color.parseColor("#94A3B8"));
            btnToggleService.setText("▶ စတင်ချိတ်ဆက်မည် (Start Remote Ready)");
            btnToggleService.setBackground(roundedBg(Color.parseColor("#0284C7"), Color.parseColor("#38BDF8"), 10));
            tvStatusBadge.setText("● ရပ်ထားပါသည် (Ready to Start)");
            tvStatusBadge.setBackground(roundedBg(Color.parseColor("#1E293B"), Color.parseColor("#334155"), 12));
        }
    }

    @Override
    public void onStateChanged(String status, boolean online, boolean sessionActive, String activeTech, String pendingTech) {
        refreshUi();
        tvStatusBadge.setText("● " + status);
        if (sessionActive) {
            tvStatusBadge.setBackground(roundedBg(Color.parseColor("#064E3B"), Color.parseColor("#10B981"), 12));
        } else if (online) {
            tvStatusBadge.setBackground(roundedBg(Color.parseColor("#0C4A6E"), Color.parseColor("#38BDF8"), 12));
        } else {
            tvStatusBadge.setBackground(roundedBg(Color.parseColor("#1E293B"), Color.parseColor("#334155"), 12));
        }

        if (pendingTech != null) {
            showApprovalDialog(pendingTech);
        }
    }

    private void showApprovalDialog(String techName) {
        if (approvalDialog != null && approvalDialog.isShowing()) {
            return;
        }
        approvalDialog = new AlertDialog.Builder(this)
                .setTitle("PC မှ ချိတ်ဆက်ခွင့်တောင်းနေသည်")
                .setMessage(techName + " မှ သင့်ဖုန်းမျက်နှာပြင်ကို ကြည့်ရှုထိန်းချုပ်ခွင့် တောင်းဆိုနေပါသည်။ ခွင့်ပြုမလား?")
                .setCancelable(false)
                .setPositiveButton("ခွင့်ပြုမည် (Allow)", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        RemoteSupportService svc = RemoteSupportService.getInstance();
                        if (svc != null) svc.respondToApproval(true);
                    }
                })
                .setNegativeButton("ငြင်းမည် (Decline)", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        RemoteSupportService svc = RemoteSupportService.getInstance();
                        if (svc != null) svc.respondToApproval(false);
                    }
                })
                .show();
    }
}
