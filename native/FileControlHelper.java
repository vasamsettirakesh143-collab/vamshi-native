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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

public class FileControlHelper {

    private static final int MAX_READ_BYTES = 16 * 1024;
    private static final int MAX_LIST_ITEMS = 35;
    private static final int MAX_SEARCH_RESULTS = 25;
    private static final int MAX_SEARCH_VISITED = 4000;
    private static final int MAX_SEARCH_DEPTH = 5;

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
            cleaned = "Documents/notes.txt";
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
            File target = resolveFileSmart(root, cleaned);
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
                return listFiles(context, makeRelativeDisplay(root, target));
            }

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (FileInputStream fis = new FileInputStream(target)) {
                byte[] buf = new byte[4096];
                int total = 0;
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
            File dir = cleaned.isEmpty() ? root : resolveFileSmart(root, cleaned);
            if (dir == null || !dir.exists()) {
                return "Folder not found: " + (cleaned.isEmpty() ? "Storage" : cleaned) + ".";
            }
            if (!dir.isDirectory()) {
                return makeRelativeDisplay(root, dir) + " is a file (" + formatSize(dir.length()) + ").";
            }

            File[] children = dir.listFiles();
            if (children == null || children.length == 0) {
                return (cleaned.isEmpty() ? "Internal storage" : makeRelativeDisplay(root, dir)) + " is empty.";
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

    public static String searchFiles(Context context, String rawQuery, String rawFolder) {
        if (!hasStorageAccess(context)) {
            openStoragePermissionSettings(context);
            return "Please enable All Files Access for Vamshi in settings so I can search your phone files.";
        }
        String query = rawQuery == null ? "" : rawQuery.trim().toLowerCase(Locale.US);
        String folder = cleanRelativePath(rawFolder);
        if (query.isEmpty()) {
            return listFiles(context, folder);
        }
        if (isBlockedPath(folder)) {
            return "For safety, I stay out of Android system folders.";
        }

        try {
            File root = Environment.getExternalStorageDirectory();
            File startDir = folder.isEmpty() ? root : resolveFileSmart(root, folder);
            if (startDir == null || !startDir.exists() || !startDir.isDirectory()) {
                startDir = root;
            }

            String[] tokens = query.split("\\s+");
            List<String> matches = new ArrayList<>();
            int[] visited = new int[]{0};
            searchRecursive(root, startDir, tokens, 0, visited, matches);

            if (matches.isEmpty()) {
                return "No files or folders matching \"" + rawQuery.trim() + "\" were found"
                        + (folder.isEmpty() ? " on storage." : " in " + folder + ".");
            }
            StringBuilder sb = new StringBuilder();
            sb.append("SEARCH_RESULTS: Found ").append(matches.size())
                    .append(matches.size() == 1 ? " match" : " matches")
                    .append(" for \"").append(rawQuery.trim()).append("\": ");
            for (int i = 0; i < matches.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(matches.get(i));
            }
            return sb.toString();
        } catch (Exception e) {
            return "Could not search files: " + e.getClass().getSimpleName();
        }
    }

    private static void searchRecursive(File root, File dir, String[] tokens, int depth, int[] visited, List<String> matches) {
        if (dir == null || depth > MAX_SEARCH_DEPTH || matches.size() >= MAX_SEARCH_RESULTS || visited[0] >= MAX_SEARCH_VISITED) {
            return;
        }
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File f : children) {
            if (matches.size() >= MAX_SEARCH_RESULTS || visited[0] >= MAX_SEARCH_VISITED) return;
            visited[0]++;
            String name = f.getName();
            if (name.startsWith(".") || name.equalsIgnoreCase("Android")) continue;
            String lower = name.toLowerCase(Locale.US);
            boolean matched = true;
            for (String tok : tokens) {
                if (!tok.isEmpty() && !lower.contains(tok)) {
                    matched = false;
                    break;
                }
            }
            if (matched) {
                String rel = makeRelativeDisplay(root, f);
                if (f.isDirectory()) {
                    matches.add(rel + " (folder)");
                } else {
                    matches.add(rel + " (" + formatSize(f.length()) + ")");
                }
            }
            if (f.isDirectory()) {
                searchRecursive(root, f, tokens, depth + 1, visited, matches);
            }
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
            File target = resolveFileSmart(root, cleaned);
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

    private static File resolveFileSmart(File root, String relPath) {
        File direct = resolveSafeFile(root, relPath);
        if (direct == null || direct.exists()) {
            return direct;
        }
        String[] segments = relPath.split("/");
        File cur = root;
        for (int idx = 0; idx < segments.length; idx++) {
            String seg = segments[idx];
            if (seg.isEmpty()) continue;
            File exactChild = new File(cur, seg);
            if (exactChild.exists()) {
                cur = exactChild;
                continue;
            }
            File[] siblings = cur.listFiles();
            File matched = null;
            boolean isLast = (idx == segments.length - 1);
            if (siblings != null) {
                for (File s : siblings) {
                    if (s.getName().equalsIgnoreCase(seg)) {
                        matched = s;
                        break;
                    }
                }
                if (matched == null && isLast) {
                    for (File s : siblings) {
                        String sn = s.getName().toLowerCase(Locale.US);
                        if (sn.equals(seg.toLowerCase(Locale.US) + ".txt")
                                || sn.equals(seg.toLowerCase(Locale.US) + ".md")) {
                            matched = s;
                            break;
                        }
                    }
                }
            }
            if (matched == null) {
                return direct;
            }
            cur = matched;
        }
        return resolveSafeFile(root, makeRelativeDisplay(root, cur));
    }

    private static String cleanRelativePath(String rawPath) {
        if (rawPath == null) return "";
        String p = rawPath.trim().replace("\\", "/");
        p = p.replaceFirst("^/storage/emulated/0/?", "");
        p = p.replaceFirst("^/sdcard/?", "");
        p = p.replaceAll("^/+|/+$", "");
        if (p.isEmpty()) return "";
        String fullLower = p.toLowerCase(Locale.US);
        if (fullLower.equals("storage") || fullLower.equals("internal storage")
                || fullLower.equals("root") || fullLower.equals("files") || fullLower.equals("my files")) {
            return "";
        }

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
