package com.delivery.assistant;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public final class StorageBackupManager {
    private StorageBackupManager() {}

    public static String exportAllAppData(Context context) {
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.TAIWAN).format(new Date());
        String fileName = "delivery_backup_" + stamp + ".zip";
        Uri savedUri = null;
        File fallbackFile = null;

        try {
            OutputStream output;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
                values.put(MediaStore.MediaColumns.MIME_TYPE, "application/zip");
                values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS + "/外送助手備份");
                savedUri = context.getContentResolver().insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (savedUri == null) return "儲存失敗：無法建立 ZIP 檔案";
                output = context.getContentResolver().openOutputStream(savedUri);
                if (output == null) throw new IOException("無法開啟 ZIP 輸出串流");
            } else {
                File documents = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS);
                if (documents == null) throw new IOException("無法取得文件儲存位置");
                File backupDir = new File(documents, "backups");
                if (!backupDir.exists() && !backupDir.mkdirs()) {
                    throw new IOException("無法建立備份資料夾");
                }
                fallbackFile = new File(backupDir, fileName);
                output = new FileOutputStream(fallbackFile);
            }

            try (ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(output))) {
                File dataRoot = context.getFilesDir().getParentFile();
                if (dataRoot == null || !dataRoot.isDirectory()) {
                    throw new IOException("找不到 APP 資料目錄");
                }
                zipDirectory(dataRoot, "app_data", zip);
                zip.finish();
            }
            return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    ? "下載／外送助手備份/" + fileName
                    : fallbackFile.getAbsolutePath();
        } catch (Exception e) {
            if (savedUri != null) {
                try { context.getContentResolver().delete(savedUri, null, null); }
                catch (Exception ignored) {}
            }
            if (fallbackFile != null && fallbackFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                fallbackFile.delete();
            }
            return "儲存失敗：" + (e.getMessage() == null
                    ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    public static boolean wipeAllAppData(Context context) {
        File dataRoot = context.getFilesDir().getParentFile();
        if (dataRoot == null) return false;

        boolean ok = true;
        ok &= deleteRecursive(context.getFilesDir());
        ok &= deleteRecursive(context.getCacheDir());
        ok &= deleteRecursive(context.getCodeCacheDir());
        ok &= deleteRecursive(context.getDatabasePath("wipe_marker").getParentFile());
        ok &= deleteRecursive(new File(dataRoot, "shared_prefs"));
        return ok;
    }

    private static void zipDirectory(File source, String prefix, ZipOutputStream zip)
            throws IOException {
        File[] children = source.listFiles();
        if (children == null) return;
        byte[] buffer = new byte[8192];

        for (File file : children) {
            if (file.isDirectory()) {
                zipDirectory(file, prefix + "/" + file.getName(), zip);
            } else if (file.isFile()) {
                zip.putNextEntry(new ZipEntry(prefix + "/" + file.getName()));
                try (BufferedInputStream input =
                             new BufferedInputStream(new FileInputStream(file))) {
                    int length;
                    while ((length = input.read(buffer)) != -1) {
                        zip.write(buffer, 0, length);
                    }
                }
                zip.closeEntry();
            }
        }
    }

    private static boolean deleteRecursive(File target) {
        if (target == null || !target.exists()) return true;
        boolean ok = true;
        if (target.isDirectory()) {
            File[] children = target.listFiles();
            if (children != null) {
                for (File child : children) ok &= deleteRecursive(child);
            } else {
                ok = false;
            }
        }
        return target.delete() && ok;
    }
}
