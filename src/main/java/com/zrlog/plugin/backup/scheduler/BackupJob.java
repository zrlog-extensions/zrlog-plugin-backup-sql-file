package com.zrlog.plugin.backup.scheduler;

import com.zrlog.plugin.IOSession;
import com.google.gson.Gson;
import com.zrlog.plugin.backup.Application;
import com.zrlog.plugin.backup.model.BackupConfigValues;
import com.zrlog.plugin.backup.model.WebsiteKeyRequest;
import com.zrlog.plugin.backup.scheduler.handle.BackupExecution;
import com.zrlog.plugin.backup.service.BackupProtectionRepository;
import com.zrlog.plugin.backup.service.RestoreDrillService;
import com.zrlog.plugin.backup.service.SqliteBackup;
import com.zrlog.plugin.backup.util.AESCrypto;
import com.zrlog.plugin.common.IOUtil;
import com.zrlog.plugin.common.LoggerUtil;
import com.zrlog.plugin.common.SecurityUtils;
import com.zrlog.plugin.data.codec.ContentType;
import com.zrlog.plugin.message.DbPropertiesResponse;
import com.zrlog.plugin.type.ActionType;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.logging.Level;
import java.util.logging.Logger;

public class BackupJob implements Runnable {

    private static final Logger LOGGER = LoggerUtil.getLogger(BackupJob.class);

    private final IOSession ioSession;

    public BackupJob(IOSession ioSession) {
        this.ioSession = ioSession;
    }


    private String buildSqlFileName(String dbName, String backupPassword) {
        StringJoiner sj = new StringJoiner("_");
        sj.add(dbName);
        sj.add(new SimpleDateFormat("yyyyMMddHHmmss").format(new Date()));
        sj.add(UUID.randomUUID().toString().replace("-", ""));
        return sj + ".sql" + (Objects.nonNull(backupPassword) && !backupPassword.trim().isEmpty() ? ".encrypted" : "");
    }


    public BackupResultVO backup(String backupFilePath, String backupPassword) throws Exception {
        DbPropertiesResponse responseSync = ioSession.getResponseSync(ContentType.JSON, new HashMap<>(), ActionType.GET_DB_PROPERTIES, DbPropertiesResponse.class);
        try (FileInputStream fileInputStream = new FileInputStream(responseSync.getDbProperties())) {
            Properties properties = new Properties();
            properties.load(fileInputStream);
            String jdbcUrl = properties.getProperty("jdbcUrl", "");
            if (jdbcUrl.startsWith("jdbc:sqlite:")) {
                BackupResultVO saved = SqliteBackup.create(jdbcUrl, new File(backupFilePath).toPath(), backupPassword);
                clearFile(backupFilePath, saved.getFile());
                return saved;
            }
            URI uri = new URI(properties.getProperty("jdbcUrl").replace("jdbc:", ""));
            String dbName = uri.getPath().replace("/", "");
            BackupExecution backupExecution = new BackupExecution();
            BackupFileInfo backupFileInfo = backupExecution.dumpToFile(properties.getProperty("user"), uri.getPort(), uri.getHost(), dbName, properties.getProperty("password"), backupPassword);
            String newFileMd5 = backupFileInfo.getSourceFileMd5();
            File dumpFile = backupFileInfo.getResultFile();
            File dbFile = new File(backupFilePath + "/" + buildSqlFileName(dbName, backupPassword));
            if (!dbFile.getParentFile().exists()) {
                dbFile.getParentFile().mkdirs();
            }
            File[] subFiles = dbFile.getParentFile().listFiles();
            if (Objects.nonNull(subFiles)) {
                for (File file : subFiles) {
                    if (!isSqlFile(file) || SqliteBackup.matches(file)) {
                        continue;
                    }
                    if (isSqlEncryptedFile(file)) {
                        try {
                            String resource = SecurityUtils.md5(new AESCrypto(backupPassword).decrypt(IOUtil.getByteByInputStream(new FileInputStream(file))));
                            if (Objects.equals(resource, newFileMd5)) {
                                dumpFile.delete();
                                return new BackupResultVO(file, false, dbName);
                            }
                        } catch (Exception e) {
                            //ignore
                        }
                    }
                    if (Objects.equals(newFileMd5, SecurityUtils.md5ByFile(file))) {
                        dumpFile.delete();
                        return new BackupResultVO(file, false, dbName);
                    }
                }
            }
            //to final file
            Files.move(dumpFile.toPath(), dbFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            clearFile(backupFilePath, dbFile);
            return new BackupResultVO(dbFile, true, dbName);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private BackupResultVO backupThenStoreToPrivateStore(String backupFilePath, String backupPassword) throws Exception {
        BackupResultVO resultVO = backup(backupFilePath, backupPassword);
        File file = resultVO.getFile();
        if (file == null || !file.exists() || file.length() == 0) {
            throw new RuntimeException("Backup file not generated or size is 0");
        }
        if (!resultVO.isNewFile()) {
            return resultVO;
        }
        try {
            Map<String, String[]> map = new HashMap<>();
            map.put("fileInfo", new String[]{resultVO.getFile() + "," + resultVO.getDbName() + "/" + resultVO.getFile().getName()});
            ioSession.requestService("uploadToPrivateService", map);
        } catch (Exception e) {
            LOGGER.log(Level.SEVERE, "UploadToPrivate error", e);
        }
        return resultVO;
    }

    public static boolean isSqlFile(File file) {
        return file.getName().endsWith(".sql") || isSqlEncryptedFile(file) || SqliteBackup.matches(file);
    }

    public static boolean isSqlEncryptedFile(File file) {
        return file.getName().endsWith(".sql.encrypted");
    }

    private void clearFile(String backupPath, File saved) {
        if (Objects.isNull(backupPath)) {
            return;
        }
        File dbPath = new File(backupPath);
        if (!dbPath.exists()) {
            return;
        }
        File[] files = dbPath.listFiles();
        if (Objects.isNull(files)) {
            return;
        }
        List<File> fileList = new ArrayList<>();
        boolean sqlite = SqliteBackup.matches(saved);
        for (File file : files) {
            if (file.isFile() && !Files.isSymbolicLink(file.toPath()) && !file.equals(saved)
                    && isSqlFile(file) && sqlite == SqliteBackup.matches(file)) {
                fileList.add(file);
            }
        }
        int keepPrevious = Application.maxBackupSqlFileCount - 1;
        if (fileList.size() > keepPrevious) {
            fileList.sort(Comparator.comparingLong(File::lastModified));
            List<File> needRemoveFileList = fileList.subList(0, fileList.size() - keepPrevious);
            for (File file : needRemoveFileList) {
                file.delete();
            }
        }
    }

    public synchronized void recordBackupHistory(boolean success, int count, String msg) {
        try {
            BackupConfigValues response = ioSession.getResponseSync(ContentType.JSON, WebsiteKeyRequest.of("syncHistory"),
                    ActionType.GET_WEBSITE, BackupConfigValues.class);
            String syncHistoryJson = response != null ? response.getSyncHistory() : null;

            List<Map<String, Object>> historyList = null;
            if (syncHistoryJson != null && !syncHistoryJson.trim().isEmpty()) {
                try {
                    historyList = new Gson().fromJson(syncHistoryJson, List.class);
                } catch (Exception e) {
                    historyList = new ArrayList<>();
                }
            }
            if (historyList == null) {
                historyList = new ArrayList<>();
            }

            Map<String, Object> newLog = new HashMap<>();
            newLog.put("time", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()));
            newLog.put("success", success);
            newLog.put("filesCount", count);
            newLog.put("message", msg);

            historyList.add(0, newLog);

            while (historyList.size() > 15) {
                historyList.remove(historyList.size() - 1);
            }

            String newJson = new Gson().toJson(historyList);
            Map<String, Object> setMap = new HashMap<>();
            setMap.put("syncHistory", newJson);
            ioSession.getResponseSync(ContentType.JSON, setMap, ActionType.SET_WEBSITE, Object.class);
        } catch (Exception e) {
            LOGGER.log(Level.SEVERE, "Failed to record backup history", e);
        }
    }

    private String resolveBackupFilePath(BackupConfigValues response) {
        String backupFilePath = Application.sqlPath;
        if (response != null && response.getBackupFilePath() != null) {
            backupFilePath = response.getBackupFilePath();
        }
        if (Objects.isNull(backupFilePath) || backupFilePath.isEmpty()) {
            backupFilePath = Application.sqlPath;
        }
        return backupFilePath;
    }

    private int countSqlFiles(String backupFilePath) {
        File[] files = new File(backupFilePath).listFiles();
        int count = 0;
        if (files != null) {
            for (File f : files) {
                if (f.isFile() && isSqlFile(f)) {
                    count++;
                }
            }
        }
        return count;
    }

    public BackupRunResult runBackup(boolean uploadToPrivateStore, String successMessage, String errorPrefix) {
        BackupRunResult runResult = new BackupRunResult();
        try {
            BackupConfigValues response = ioSession.getResponseSync(ContentType.JSON,
                    WebsiteKeyRequest.of("backupPassword,backupFilePath"), ActionType.GET_WEBSITE, BackupConfigValues.class);
            String backupFilePath = resolveBackupFilePath(response);
            String backupPassword = response != null ? response.getBackupPassword() : null;
            BackupResultVO resultVO = uploadToPrivateStore
                    ? backupThenStoreToPrivateStore(backupFilePath, backupPassword)
                    : backup(backupFilePath, backupPassword);
            if (resultVO.getFile() == null || !resultVO.getFile().exists() || resultVO.getFile().length() == 0) {
                throw new RuntimeException("Backup file not generated or size is 0");
            }
            int count = countSqlFiles(backupFilePath);
            String message = resultVO.isNewFile() ? successMessage : "Backup skipped, no database changes detected";
            recordBackupHistory(true, count, message);
            runResult.setSuccess(true);
            runResult.setFilesCount(count);
            runResult.setFileName(resultVO.getFile().getName());
            runResult.setFileSha256(RestoreDrillService.sha256(resultVO.getFile()));
            runResult.setNewFile(resultVO.isNewFile());
            runResult.setCompletedAt(System.currentTimeMillis());
            runResult.setMessage(message);
            BackupProtectionRepository.recordBackup(ioSession, runResult);
        } catch (URISyntaxException e) {
            String message = "jdbcUrl error: " + e.getMessage();
            LOGGER.log(Level.SEVERE, "jdbcUrl error", e);
            recordBackupHistory(false, 0, message);
            runResult.setSuccess(false);
            runResult.setMessage(message);
        } catch (Exception e) {
            String message = errorPrefix + ": " + e.getMessage();
            LOGGER.log(Level.SEVERE, "", e);
            recordBackupHistory(false, 0, message);
            runResult.setSuccess(false);
            runResult.setMessage(message);
        }
        return runResult;
    }

    @Override
    public void run() {
        runBackup(true, "Scheduled backup completed successfully", "Backup error");
    }

    public static void main(String[] args) throws IOException {
        File.createTempFile("test", "tt").renameTo(new File("/tmp/1"));
    }
}
