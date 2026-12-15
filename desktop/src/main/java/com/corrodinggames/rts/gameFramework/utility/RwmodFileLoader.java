package com.corrodinggames.rts.gameFramework.utility;

import com.corrodinggames.rts.game.units.custom.logicBooleans.VariableScope;
import com.corrodinggames.rts.gameFramework.GameEngine;
import com.corrodinggames.rts.gameFramework.Utility;
import com.corrodinggames.rts.gameFramework.file.FileHelper;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;

/* JADX INFO: renamed from: com.corrodinggames.rts.gameFramework.utility.ag */
/* JADX INFO: loaded from: game-lib.jar:com/corrodinggames/rts/gameFramework/utility/ag.class */
public class RwmodFileLoader extends IFileLoader {
    static HashMap zipFileCache = new HashMap();
    private static final String ARCHIVE_EXTENSION = ".rwmod";

    public static void logZipMessage(String str) {
        GameEngine.log("Zip: " + str);
    }

    @Override // com.corrodinggames.rts.gameFramework.utility.IFileLoader
    /* JADX INFO: renamed from: a */
    public boolean exists(String str) {
        if (isArchiveRoot(str)) {
            return true;
        }
        ZipHelper zipHelperD = getOrOpenZipHelper(str, true);
        if (zipHelperD == null) {
            return false;
        }
        return zipHelperD.c(getPathInZip(str));
    }

    @Override // com.corrodinggames.rts.gameFramework.utility.IFileLoader
    /* JADX INFO: renamed from: f */
    public String convertAbstractPathForDebug(String str) {
        return str;
    }

    public static boolean isRwmodPath(String path) {
        return rwmodArchiveEnd(path) != -1;
    }

    private static int rwmodArchiveEnd(String path) {
        for (int index = path.indexOf(ARCHIVE_EXTENSION); index != -1; index = path.indexOf(ARCHIVE_EXTENSION, index + 1)) {
            int end = index + ARCHIVE_EXTENSION.length();
            if (end < path.length() && path.charAt(end) != '/' && path.charAt(end) != '\\') {
                continue;
            }
            // 源码候选路径可位于真实的 .rwmod 目录下，继续寻找其后的归档边界。
            if (!new File(path.substring(0, end)).isDirectory()) {
                return end;
            }
        }
        return -1;
    }

    private static boolean isArchiveRoot(String path) {
        int end = rwmodArchiveEnd(path);
        return end != -1 && (end == path.length() || end == path.length() - 1);
    }

    @Override // com.corrodinggames.rts.gameFramework.utility.IFileLoader
    /* JADX INFO: renamed from: d */
    public boolean isDirectory(String str) {
        if (isArchiveRoot(str)) {
            return true;
        }
        ZipHelper zipHelperD = getOrOpenZipHelper(str, true);
        if (zipHelperD == null) {
            return false;
        }
        return zipHelperD.d(getPathInZip(str));
    }

    @Override // com.corrodinggames.rts.gameFramework.utility.IFileLoader
    /* JADX INFO: renamed from: e */
    public boolean createDirectory(String str) {
        logZipMessage("createDirectory not supported in zip files: " + str);
        return false;
    }

    @Override // com.corrodinggames.rts.gameFramework.utility.IFileLoader
    /* JADX INFO: renamed from: b */
    public String[] listDir(String str) {
        ZipHelper zipHelperD = getOrOpenZipHelper(str, true);
        if (zipHelperD == null) {
            return null;
        }
        return zipHelperD.e(getPathInZip(str));
    }

    @Override // com.corrodinggames.rts.gameFramework.utility.IFileLoader
    /* JADX INFO: renamed from: a */
    public long getSize(String str, boolean z) {
        ZipHelper zipHelperD = getOrOpenZipHelper(str, z);
        if (zipHelperD == null) {
            return -1L;
        }
        return zipHelperD.h(getPathInZip(str));
    }

    @Override // com.corrodinggames.rts.gameFramework.utility.IFileLoader
    /* JADX INFO: renamed from: b */
    public AssetInputStream openAssetInputStream(String str, boolean z) {
        ZipHelper zipHelperD = getOrOpenZipHelper(str, z);
        if (zipHelperD == null) {
            return null;
        }
        return zipHelperD.i(getPathInZip(str));
    }

    @Override // com.corrodinggames.rts.gameFramework.utility.IFileLoader
    /* JADX INFO: renamed from: g */
    public long getLastModified(String str) {
        String strJ = getRwmodArchivePath(str);
        IFileLoader zipFileLoaderForPath = FileLoaderFactory.getZipFileLoaderForPath(strJ);
        if (zipFileLoaderForPath != null) {
            return zipFileLoaderForPath.getLastModified(strJ);
        }
        return new File(strJ).lastModified();
    }

    @Override // com.corrodinggames.rts.gameFramework.utility.IFileLoader
    /* JADX INFO: renamed from: c */
    public OutputStream openOutputStream(String str, boolean z) {
        logZipMessage("writableOutputSteam not supported in zip files: " + str);
        return null;
    }

    @Override // com.corrodinggames.rts.gameFramework.utility.IFileLoader
    /* JADX INFO: renamed from: a */
    public boolean rename(String str, String str2) {
        logZipMessage("Rename not supported in zip files: " + str + " to " + str2);
        return false;
    }

    @Override // com.corrodinggames.rts.gameFramework.utility.IFileLoader
    /* JADX INFO: renamed from: c */
    public boolean delete(String str) {
        logZipMessage("Delete not supported in zip files: " + str);
        return false;
    }

    public static String getRwmodArchivePath(String path) {
        int end = rwmodArchiveEnd(path);
        if (end == -1) {
            throw new RuntimeException("Could not find .rwmod in path: " + path);
        }
        return path.substring(0, end);
    }

    public static ZipHelper getOrOpenZipHelper(String str, boolean z) {
        ZipHelper zipHelper;
        String strConvertAbstractPath;
        String strJ = getRwmodArchivePath(str);
        synchronized (zipFileCache) {
            ZipHelper zipHelper2 = (ZipHelper) zipFileCache.get(strJ);
            if (zipHelper2 == null) {
                if (z) {
                    strConvertAbstractPath = strJ;
                } else {
                    strConvertAbstractPath = FileHelper.convertAbstractPath(strJ);
                }
                try {
                    try {
                        zipHelper2 = new ZipHelper(strJ, strConvertAbstractPath);
                        zipFileCache.put(strJ, zipHelper2);
                    } catch (IOException openZipException) {
                        logZipMessage("Failed to open source zip: '" + strConvertAbstractPath + "'");
                        openZipException.printStackTrace();
                        String str2 = "Failed to open zip, " + openZipException.getMessage();
                        if (FileHelper.isDirectory(strJ)) {
                            logZipMessage("isDirectory: " + strJ);
                            str2 = "Failed to open .rwmod file (Appears to be a directory!). Please remove .rwmod from any folder names.";
                        }
                        FileHelper.setWritePath(str2 + VariableScope.nullOrMissingString);
                        return null;
                    }
                } catch (IllegalArgumentException e2) {
                    logZipMessage("Failed to open source zip: '" + strConvertAbstractPath + "'");
                    e2.printStackTrace();
                    FileHelper.setWritePath("Failed to open zip, " + e2.getMessage());
                    return null;
                }
            }
            zipHelper = zipHelper2;
        }
        return zipHelper;
    }

    public static void closeZipFile(String str, boolean z) {
        final String strJ = getRwmodArchivePath(str);
        synchronized (zipFileCache) {
            final ZipHelper zipHelper = (ZipHelper) zipFileCache.remove(strJ);
            if (zipHelper != null) {
                GameEngine.log("Closing zip file: " + strJ);
                new Thread(new Runnable() { // from class: com.corrodinggames.rts.gameFramework.utility.ag.1
                    @Override // java.lang.Runnable
                    public void run() {
                        try {
                            Thread.sleep(1500L);
                        } catch (InterruptedException e) {
                            e.printStackTrace();
                        }
                        GameEngine.log("Running delayed close of zip: " + strJ);
                        zipHelper.a();
                    }
                }).start();
            }
        }
    }

    public void closeModFile(String str) {
        closeZipFile(str, false);
    }

    @Override // com.corrodinggames.rts.gameFramework.utility.IFileLoader
    /* JADX INFO: renamed from: a */
    public void closeAll() {
    }

    public static String getPathInZip(String str) {
        String strSubstring = str.substring(getRwmodArchivePath(str).length());
        if (strSubstring.startsWith("/") || strSubstring.startsWith("\\")) {
            strSubstring = strSubstring.substring(1);
        }
        if (strSubstring.startsWith("/") || strSubstring.startsWith("\\")) {
            strSubstring = strSubstring.substring(1);
        }
        if (strSubstring.contains("\\")) {
            strSubstring = strSubstring.replace("\\", "/");
        }
        if (strSubstring.contains("..")) {
            String[] strArrSplitByChar = Utility.splitByChar(strSubstring, '/');
            ArrayList arrayList = new ArrayList(strArrSplitByChar.length);
            int i = 0;
            for (int length = strArrSplitByChar.length - 1; length >= 0; length--) {
                if (strArrSplitByChar[length].equals("..")) {
                    i++;
                } else if (i > 0) {
                    i--;
                } else {
                    arrayList.add(0, strArrSplitByChar[length]);
                }
            }
            if (i != 0) {
                logZipMessage("getPathInZip: Backtracking attempt out of zip: " + strSubstring);
            }
            strSubstring = Utility.joinStrings("/", arrayList);
        }
        return strSubstring;
    }
}
