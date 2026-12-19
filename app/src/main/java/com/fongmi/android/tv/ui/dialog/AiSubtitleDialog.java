package com.fongmi.android.tv.ui.dialog;

import android.app.Activity;
import android.text.TextUtils;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import com.fongmi.android.tv.databinding.DialogAiSubtitleBinding;
import com.fongmi.android.tv.subtitle.AiSubtitle;

/** Configures the Magpie/OpenAI-compatible translation endpoint. */
public final class AiSubtitleDialog {

    private AiSubtitleDialog() {
    }

    public static void show(Activity activity, Runnable onConfigured) {
        if (activity == null || activity.isFinishing()) return;

        DialogAiSubtitleBinding binding = DialogAiSubtitleBinding.inflate(activity.getLayoutInflater());
        binding.baseUrl.setText(AiSubtitle.baseUrl(activity));
        binding.model.setText(AiSubtitle.model(activity));
        binding.targetLang.setText(AiSubtitle.targetLang(activity));
        binding.apiKey.setText(AiSubtitle.apiKey(activity));
        binding.useMagpie.setOnClickListener(view -> {
            binding.baseUrl.setText(AiSubtitle.magpieBaseUrl());
            binding.model.setText(AiSubtitle.magpieModel());
            Toast.makeText(activity, "已选择主服务器 Magpie", Toast.LENGTH_SHORT).show();
        });

        new AlertDialog.Builder(activity)
                .setTitle("AI 字幕翻译")
                .setMessage("默认使用主服务器 Magpie。输入 Gateway API Key 后，选择外文字幕文件翻译成目标语言。")
                .setView(binding.getRoot())
                .setNegativeButton(android.R.string.cancel, null)
                .setNeutralButton("仅保存设置", (dialog, which) -> {
                    saveConfig(activity, binding);
                    Toast.makeText(activity, "AI 字幕设置已保存", Toast.LENGTH_SHORT).show();
                })
                .setPositiveButton("选择字幕并翻译", (dialog, which) -> {
                    saveConfig(activity, binding);
                    if (onConfigured != null) onConfigured.run();
                })
                .show();
    }

    private static void saveConfig(Activity activity, DialogAiSubtitleBinding binding) {
        String base = binding.baseUrl.getText().toString().trim();
        String key = binding.apiKey.getText().toString().trim();
        String model = binding.model.getText().toString().trim();
        String target = binding.targetLang.getText().toString().trim();
        if (TextUtils.isEmpty(base)) base = "https://api.openai.com/v1";
        if (TextUtils.isEmpty(model)) model = "gpt-4o-mini";
        if (TextUtils.isEmpty(target)) target = "Simplified Chinese";
        AiSubtitle.save(activity, base, key, model, target);
    }
}
