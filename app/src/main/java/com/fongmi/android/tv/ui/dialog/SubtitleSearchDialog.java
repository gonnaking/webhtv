package com.fongmi.android.tv.ui.dialog;

import android.app.Activity;
import android.text.TextUtils;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import com.fongmi.android.tv.databinding.DialogSubtitleSearchBinding;
import com.fongmi.android.tv.subtitle.SubtitleSearch;

import java.io.File;

/** Searches OpenSubtitles and downloads a selected subtitle. */
public final class SubtitleSearchDialog {

    private SubtitleSearchDialog() {
    }

    public static void show(Activity activity, String mediaTitle, SubtitleSearch.Callback<File> onDownloaded) {
        if (activity == null || activity.isFinishing()) return;

        DialogSubtitleSearchBinding binding = DialogSubtitleSearchBinding.inflate(activity.getLayoutInflater());
        binding.query.setText(mediaTitle == null ? "" : mediaTitle);
        binding.language.setText("zh-cn");
        binding.apiKey.setText(SubtitleSearch.apiKey(activity));

        new AlertDialog.Builder(activity)
                .setTitle("Search subtitles")
                .setView(binding.getRoot())
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("Search", (dialog, which) -> {
                    String query = binding.query.getText().toString().trim();
                    String language = binding.language.getText().toString().trim();
                    SubtitleSearch.setApiKey(activity, binding.apiKey.getText().toString());
                    search(activity, query, language, onDownloaded);
                })
                .show();
    }

    private static void search(Activity activity, String query, String language, SubtitleSearch.Callback<File> onDownloaded) {
        Toast.makeText(activity, "Searching subtitles…", Toast.LENGTH_SHORT).show();
        SubtitleSearch.search(activity, query, language, (results, error) -> activity.runOnUiThread(() -> {
            if (activity.isFinishing()) return;
            if (error != null) {
                showError(activity, error);
                return;
            }
            if (results == null || results.isEmpty()) {
                Toast.makeText(activity, "No subtitles found", Toast.LENGTH_SHORT).show();
                return;
            }
            CharSequence[] labels = new CharSequence[results.size()];
            for (int i = 0; i < results.size(); i++) labels[i] = results.get(i).toString();
            new AlertDialog.Builder(activity)
                    .setTitle("Select subtitle")
                    .setItems(labels, (dialog, index) -> download(activity, results.get(index), onDownloaded))
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
        }));
    }

    private static void download(Activity activity, SubtitleSearch.Result result, SubtitleSearch.Callback<File> onDownloaded) {
        Toast.makeText(activity, "Downloading subtitle…", Toast.LENGTH_SHORT).show();
        SubtitleSearch.download(result, (file, error) -> activity.runOnUiThread(() -> {
            if (activity.isFinishing()) return;
            if (error != null || file == null) {
                if (error != null) showError(activity, error);
                else Toast.makeText(activity, "Subtitle download failed", Toast.LENGTH_LONG).show();
                return;
            }
            if (onDownloaded != null) onDownloaded.complete(file, null);
        }));
    }

    private static void showError(Activity activity, Exception error) {
        String message = error == null || TextUtils.isEmpty(error.getMessage())
                ? "Subtitle search failed" : error.getMessage();
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
    }
}
