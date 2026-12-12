package com.vamshi.ai;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;

import androidx.core.content.ContextCompat;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;

public class FileControlHelper {

    private static final int MAX_READ_BYTES = 16 * 1024;
    private static final int MAX_LIST_ITEMS = 35;

    public static boolean hasStorageAccess(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        return ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean openStoragePermissionSettings(Context context) {
        if (context == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                Intent intent = new Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + context.getPackageName()));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(intent);
                return true;
            } catch (Exception ignored) {}
            try {
                Intent intent = new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(intent);
                return true;
            } catch (Exception ignored) {}
        }
        return false;
    }

    public static String createOrWriteFile(Context context, String rawPath, String content, boolean append) {
        if (!hasStorageAccess(context)) {
            openStoragePermissionSettings(context);
            return "Please enable All Files Access for Vamshi in settings so I can manage your phone files.";
        }
        String cleaned = cleanRelativePath(rawPath);
        if (cleaned.isEmpty()) {
            return "Tell me the file path and name, like Documents slash notes.txt.";
        }
        if (isBlockedPath(cleaned)) {
            return "For safety, I cannot modify Android or system folders.";
        }

        try {
            File root = Environment.getExternalStorageDirectory();
            File target = resolveSafeFile(root, cleaned);
            if (target == null) {
                return "That file path is invalid.";
            }
            if (target.exists() && target.isDirectory()) {
                return cleaned + " is a folder, not a file.";
            }
            File parent = target.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                return "Could not create folder for " + cleaned + ".";
            }
            String text = content != null ? content : "";
            try (FileOutputStream fos = new FileOutputStream(target, append)) {
                if (append && target.length() > 0 && !text.startsWith("\n")) {
                    fos.write("\n".getBytes(StandardCharsets.UTF_8));
                }
                fos.write(text.getBytes(StandardCharsets.UTF_8));
                fos.flush();
            }
            String rel = makeRelativeDisplay(root, target);
            return (append ? "Updated " : "Created ") + rel + ", sir.";
        } catch (Exception e) {
            return "Could not write file: " + e.getClass().getSimpleName();
        }
    }

    public static String readFile(Context context, String rawPath) {
        if (!hasStorageAccess(context)) {
            openStoragePermissionSettings(context);
            return "Please enable All Files Access for Vamshi in settings so I can read files on your phone.";
        }
        String cleaned = cleanRelativePath(rawPath);
        if (cleaned.isEmpty()) {
            return "Tell me which file you want me to read, Rakesh.";
        }
        if (isBlockedPath(cleaned)) {
            return "For safety, I stay out of Android system folders.";
        }

        try {
            File root = Environment.getExternalStorageDirectory();
            File target = resolveSafeFile(root, cleaned);
            if (target == null) {
                return "That file path is invalid.";
            }
            if (!target.exists()) {
                File parent = target.getParentFile();
                if (parent != null && parent.isDirectory()) {
                    String[] nearby = parent.list();
                    if (nearby != null && nearby.length > 0) {
                        int count = Math.min(8, nearby.length);
                        StringBuilder hint = new StringBuilder();
                        for (int i = 0; i < count; i++) {
                            if (i > 0) hint.append(", ");
                            hint.append(nearby[i]);
                        }
                        return "File not found: " + cleaned + ". Files in that folder: " + hint;
                    }
                }
                return "I could not find " + cleaned + " on your phone.";
            }
            if (target.isDirectory()) {
                return listFiles(context, cleaned);
            }

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            int total = 0;
            try (FileInputStream fis = new FileInputStream(target)) {
                int read;
                while (total < MAX_READ_BYTES && (read = fis.read(buf, 0, Math.min(buf.length, MAX_READ_BYTES - total))) != -1) {
                    baos.write(buf, 0, read);
                    total += read;
                }
            }
            byte[] rawBytes = baos.toByteArray();
            if (rawBytes.length == 0) {
                return makeRelativeDisplay(root, target) + " is empty.";
            }
            for (int i = 0; i < Math.min(rawBytes.length, 512); i++) {
                if (rawBytes[i] == 0) {
                    return makeRelativeDisplay(root, target) + " is a binary file (" + formatSize(target.length()) + "), not plain text.";
                }
            }
            String text = new String(rawBytes, StandardCharsets.UTF_8).trim();
            boolean truncated = target.length() > MAX_READ_BYTES;
            return "FILE:" + makeRelativeDisplay(root, target)
                    + (truncated ? " (first 16KB of " + formatSize(target.length()) + ")" : "")
                    + "\n" + text;
        } catch (Exception e) {
            return "Could not read file: " + e.getClass().getSimpleName();
        }
    }

    public static String listFiles(Context context, String rawPath) {
        if (!hasStorageAccess(context)) {
            openStoragePermissionSettings(context);
            return "Please enable All Files Access for Vamshi in settings so I can browse your phone folders.";
        }
        String cleaned = cleanRelativePath(rawPath);
        if (isBlockedPath(cleaned)) {
            return "For safety, I stay out of Android system folders.";
        }

        try {
            File root = Environment.getExternalStorageDirectory();
            File dir = cleaned.isEmpty() ? root : resolveSafeFile(root, cleaned);
            if (dir == null || !dir.exists()) {
                return "Folder not found: " + (cleaned.isEmpty() ? "Storage" : cleaned) + ".";
            }
            if (!dir.isDirectory()) {
                return makeRelativeDisplay(root, dir) + " is a file (" + formatSize(dir.length()) + ").";
            }

            File[] children = dir.listFiles();
            if (children == null || children.length == 0) {
                return (cleaned.isEmpty() ? "Internal storage" : cleaned) + " is empty.";
            }

            Arrays.sort(children, (a, b) -> {
                if (a.isDirectory() != b.isDirectory()) {
                    return a.isDirectory() ? -1 : 1;
                }
                return a.getName().compareToIgnoreCase(b.getName());
            });

            StringBuilder sb = new StringBuilder();
            String label = cleaned.isEmpty() ? "Internal storage" : makeRelativeDisplay(root, dir);
            sb.append(label).append(" has ").append(children.length).append(" items: ");
            int limit = Math.min(children.length, MAX_LIST_ITEMS);
            for (int i = 0; i < limit; i++) {
                File f = children[i];
                if (i > 0) sb.append(", ");
                if (f.isDirectory()) {
                    sb.append(f.getName()).append(" (folder)");
                } else {
                    sb.append(f.getName()).append(" (").append(formatSize(f.length())).append(")");
                }
            }
            if (children.length > MAX_LIST_ITEMS) {
                sb.append(", and ").append(children.length - MAX_LIST_ITEMS).append(" more.");
            }
            return sb.toString();
        } catch (Exception e) {
            return "Could not list files: " + e.getClass().getSimpleName();
        }
    }

    public static String deleteFile(Context context, String rawPath) {
        if (!hasStorageAccess(context)) {
            openStoragePermissionSettings(context);
            return "Please enable All Files Access for Vamshi in settings so I can manage your files.";
        }
        String cleaned = cleanRelativePath(rawPath);
        if (cleaned.isEmpty()) {
            return "Tell me which exact file you want to delete, Rakesh.";
        }
        if (isBlockedPath(cleaned)) {
            return "For safety, I cannot delete files inside Android system folders.";
        }

        try {
            File root = Environment.getExternalStorageDirectory();
            File target = resolveSafeFile(root, cleaned);
            if (target == null || !target.exists()) {
                return "I could not find " + cleaned + " to delete.";
            }
            if (target.isDirectory()) {
                return "For safety, I only delete individual files, not entire folders.";
            }
            String rel = makeRelativeDisplay(root, target);
            if (target.delete()) {
                return "Deleted " + rel + ", sir.";
            }
            return "Android did not allow deleting " + rel + ".";
        } catch (Exception e) {
            return "Could not delete file: " + e.getClass().getSimpleName();
        }
    }

    private static String cleanRelativePath(String rawPath) {
        if (rawPath == null) return "";
        String p = rawPath.trim().replace("\\", "/");
        p = p.replaceFirst("^/storage/emulated/0/?", "");
        p = p.replaceFirst("^/sdcard/?", "");
        p = p.replaceAll("^/+|/+$", "");
        if (p.isEmpty()) return "";

        String[] parts = p.split("/");
        if (parts.length > 0) {
            String firstLower = parts[0].toLowerCase(Locale.US);
            if (firstLower.equals("downloads") || firstLower.equals("download")) {
                parts[0] = Environment.DIRECTORY_DOWNLOADS;
            } else if (firstLower.equals("documents") || firstLower.equals("document") || firstLower.equals("docs")) {
                parts[0] = Environment.DIRECTORY_DOCUMENTS;
            } else if (firstLower.equals("pictures") || firstLower.equals("photos")) {
                parts[0] = Environment.DIRECTORY_PICTURES;
            } else if (firstLower.equals("music")) {
                parts[0] = Environment.DIRECTORY_MUSIC;
            } else if (firstLower.equals("movies") || firstLower.equals("videos")) {
                parts[0] = Environment.DIRECTORY_MOVIES;
            } else if (firstLower.equals("dcim") || firstLower.equals("camera")) {
                parts[0] = Environment.DIRECTORY_DCIM;
            }
        }
        return String.join("/", parts);
    }

    private static boolean isBlockedPath(String relPath) {
        if (relPath == null || relPath.isEmpty()) return false;
        String lower = relPath.toLowerCase(Locale.US);
        return lower.equals("android")
                || lower.startsWith("android/")
                || lower.startsWith(".")
                || lower.contains("/.")
                || lower.contains("..");
    }

    private static File resolveSafeFile(File root, String relPath) {
        try {
            File candidate = new File(root, relPath).getCanonicalFile();
            File canonicalRoot = root.getCanonicalFile();
            String rootPath = canonicalRoot.getPath();
            String candPath = candidate.getPath();
            if (!candPath.equals(rootPath) && !candPath.startsWith(rootPath + File.separator)) {
                return null;
            }
            return candidate;
        } catch (Exception e) {
            return null;
        }
    }

    private static String makeRelativeDisplay(File root, File file) {
        try {
            String rootPath = root.getCanonicalPath();
            String filePath = file.getCanonicalPath();
            if (filePath.startsWith(rootPath + File.separator)) {
                return filePath.substring(rootPath.length() + 1);
            }
            return file.getName();
        } catch (Exception e) {
            return file.getName();
        }
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return (bytes / 1024) + " KB";
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
    }
}
