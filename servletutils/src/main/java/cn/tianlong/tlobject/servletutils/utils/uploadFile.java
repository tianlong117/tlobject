package cn.tianlong.tlobject.servletutils.utils;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.servletutils.TLRequestContext;
import cn.tianlong.tlobject.servletutils.TLWServModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.utils.TLDateUtils;
import org.apache.commons.fileupload.FileItem;
import org.apache.commons.fileupload.FileUploadBase;
import org.apache.commons.fileupload.FileUploadException;
import org.apache.commons.fileupload.disk.DiskFileItemFactory;
import org.apache.commons.fileupload.servlet.ServletFileUpload;
import org.apache.commons.lang3.StringUtils;

import javax.servlet.ServletContext;
import javax.servlet.http.HttpServletRequest;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static cn.tianlong.tlobject.servletutils.TLParamString.*;

/**
 * 创建日期：${Date}${time}
 * 描述:
 * 作者:tianlong
 */
public class uploadFile extends TLWServModule {
    protected String fileTypes[];
    /** 默认保存位置改为进程工作目录下 data/uploads（不再落到 webapp 根 /uploads，避免静态直出主动内容） */
    protected String filePath = "data/uploads";
    /** 单文件大小上限（字节） */
    protected long fileSizeMax = 0;
    /** 整个 multipart 请求总大小上限（字节，<=0 不限） */
    protected long sizeMax = 0;
    /** 单次上传文件数上限（模块配置；请求参数 fileCountMax 可覆盖；<=0 不限） */
    protected int fileCountMax = 0;
    /** 可选上传根目录：配置后 filepath 必须落在该根目录内（相对 filepath 相对它解析） */
    protected String uploadRoot;
    /** 覆盖旧文件的备份目录（默认系统临时目录下 tlobject_upload_backups，不放上传/静态目录） */
    protected String backupDir;
    /** 显式允许危险扩展名（默认 false：危险扩展名强制拒绝，白名单不能放行） */
    protected boolean allowDangerousExtensions = false;
    protected String charset = UTF8;
    private static final AtomicLong AUTO_NAME_SEQ = new AtomicLong(0);

    public uploadFile() {
        super();
    }

    public uploadFile(String name) {
        super(name);
    }

    public uploadFile(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }

    @Override
    protected void initProperty() {
        super.initProperty();
        if (params != null && !params.isEmpty()) {
            if (params.get(CHARSET) != null && !params.get(CHARSET).isEmpty())
                charset = params.get(CHARSET);
            if (params.get(UPLOADFILE_P_FILETYPES) != null && !params.get(UPLOADFILE_P_FILETYPES).isEmpty())
                fileTypes = params.get(UPLOADFILE_P_FILETYPES).split(FENHAO);
            if (params.get(UPLOADFILE_P_FILEPATH) != null && !params.get(UPLOADFILE_P_FILEPATH).isEmpty())
                filePath = params.get(UPLOADFILE_P_FILEPATH);
            if (params.get(UPLOADFILE_P_UPLOADROOT) != null && !params.get(UPLOADFILE_P_UPLOADROOT).trim().isEmpty())
                uploadRoot = params.get(UPLOADFILE_P_UPLOADROOT).trim();
            if (params.get(UPLOADFILE_P_BACKUPDIR) != null && !params.get(UPLOADFILE_P_BACKUPDIR).trim().isEmpty())
                backupDir = params.get(UPLOADFILE_P_BACKUPDIR).trim();
            if (params.get(UPLOADFILE_P_ALLOWDANGEROUS) != null)
                allowDangerousExtensions = Boolean.parseBoolean(params.get(UPLOADFILE_P_ALLOWDANGEROUS).trim());
            if (params.get(UPLOADFILE_R_FILESIZEMAX) != null && !params.get(UPLOADFILE_R_FILESIZEMAX).isEmpty()) {
                try {
                    // 必须用 long：int 乘 1024*1024 超过约 2GB 会溢出为负，导致 setFileSizeMax 不执行
                    fileSizeMax = Long.parseLong(params.get(UPLOADFILE_R_FILESIZEMAX).trim()) * 1024L * 1024L;
                } catch (NumberFormatException e) {
                    putLog("fileSizeMax 配置非法: " + params.get(UPLOADFILE_R_FILESIZEMAX), LogLevel.WARN, "initProperty");
                }
            }
            Object sizeCfg = params.get(UPLOADFILE_P_SIZEMAX);
            if (sizeCfg != null && !String.valueOf(sizeCfg).trim().isEmpty()) {
                try {
                    sizeMax = Long.parseLong(String.valueOf(sizeCfg).trim());
                } catch (NumberFormatException e) {
                    putLog("sizeMax 配置非法: " + sizeCfg, LogLevel.WARN, "initProperty");
                }
            }
            if (params.get(UPLOADFILE_P_FILECOUNTMAX) != null && !params.get(UPLOADFILE_P_FILECOUNTMAX).isEmpty()) {
                try { fileCountMax = Integer.parseInt(params.get(UPLOADFILE_P_FILECOUNTMAX).trim()); }
                catch (NumberFormatException ignored) { }
            }
        }
        if (fileSizeMax <= 0 && sizeMax <= 0) {
            putLog("uploadFile 未配置文件/请求总大小上限（fileSizeMax/sizeMax），"
                    + "请确认调用方传入限制，避免大请求占满内存或磁盘", LogLevel.WARN, "initProperty");
        }
    }

    @Override
    protected TLBaseModule init() {
        return this;
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg = null;
        switch (msg.getAction()) {
            case UPLOADFILE_UPLOAD:
                returnMsg = upload(fromWho, msg);
                break;
            case UPLOADFILE_SAVEFILE:
                returnMsg = saveFile(fromWho, msg);
                break;
            case UPLOADFILE_PARSEREQUEST:
                returnMsg = parseRequest(fromWho, msg);
                break;
            default:

        }
        return returnMsg;
    }

    private static long resolveLongParam(long moduleValue, Object msgValue) {
        if (msgValue instanceof Number)
            return ((Number) msgValue).longValue();
        if (msgValue != null) {
            try { return Long.parseLong(String.valueOf(msgValue).trim()); }
            catch (NumberFormatException ignored) { }
        }
        return moduleValue;
    }

    private TLMsg parseRequest(Object fromWho, TLMsg msg) {
        HttpServletRequest request = getRequest();
        if (request == null) {
            // 文案不能用 UPLOADFILE_R_ERROR 键（值就是 "error"），会覆盖同名布尔标志
            return createMsg().setParam(UPLOADFILE_R_ERROR, true)
                    .setParam(UPLOADFILE_R_ERRORMESSAGE, "no request context");
        }
        try {
            request.setCharacterEncoding(charset);// 设置获取字体
        } catch (UnsupportedEncodingException e) {
            putLog("uploadFile: 设置编码失败 " + charset + " err=" + e.getMessage(), LogLevel.WARN, "parseRequest");
        }
        ServletContext ctx = request.getServletContext();// 获取上下文应用
        File repository = ctx == null ? null : (File) ctx.getAttribute("javax.servlet.context.tempdir");// 获取临时文件的存储路径
        if (repository == null)
            repository = new File(System.getProperty("java.io.tmpdir"));
        // 每次请求独立临时目录：解析中途失败/超限时可整目录清理，不会误删其它并发请求的临时文件
        File requestTempDir = new File(repository,
                "upload_" + UUID.randomUUID().toString().replace("-", ""));
        if (!requestTempDir.exists() && !requestTempDir.mkdirs()) {
            return createMsg().setParam(UPLOADFILE_R_ERROR, true)
                    .setParam(UPLOADFILE_R_ERRORMESSAGE, "无法创建上传临时目录: " + requestTempDir);
        }
        // 挂到请求上下文，请求结束自动清理：只调 parseRequest 不调 saveFile 也不再泄漏临时目录
        TLRequestContext.addCleanup(() -> deleteDirQuietly(requestTempDir));
        int upFileCountMax = resolveFileCountMax(fileCountMax, msg.getParam(UPLOADFILE_P_FILECOUNTMAX));
        LimitedDiskFileItemFactory factory = new LimitedDiskFileItemFactory(upFileCountMax);
        factory.setRepository(requestTempDir);// 设置本次请求的仓库
        ServletFileUpload handler = new ServletFileUpload(factory);// 实例化 servletFileupload 上传
        // 参数可能来自 XML 配置（TLWUploadInInterface 传的是 String）或 webui（int）：
        // 直接 (int) 强转对 String 会 CCE；用 long 防大文件配置溢出
        long upfileSizeMax = resolveLongParam(fileSizeMax, msg.getParam(UPLOADFILE_P_FILESIZE));
        if (upfileSizeMax > 0)
            handler.setFileSizeMax(upfileSizeMax);
        // 整个请求总大小上限：在完整 parseRequest 之前生效，避免"先塞满临时盘再被文件数限制拒绝"
        long upSizeMax = resolveLongParam(sizeMax, msg.getParam(UPLOADFILE_P_SIZEMAX));
        if (upSizeMax <= 0 && upfileSizeMax > 0 && upFileCountMax > 0) {
            // 未显式配 sizeMax 时有界上限：单文件上限 * 文件数上限（溢出饱和），避免无限总大小
            upSizeMax = upfileSizeMax > Long.MAX_VALUE / upFileCountMax
                    ? Long.MAX_VALUE : upfileSizeMax * upFileCountMax;
        }
        if (upSizeMax > 0)
            handler.setSizeMax(upSizeMax);
        List<FileItem> items = null;
        try {
            items = handler.parseRequest(request);
        } catch (FileUploadBase.FileSizeLimitExceededException e) {
            deleteDirQuietly(requestTempDir);
            return createMsg().setParam(UPLOADFILE_R_ERROR, true)
                    .setParam(UPLOADFILE_R_FILESIZEMAX, upfileSizeMax)
                    .setParam(UPLOADFILE_R_ERRORMESSAGE, "文件大小超过限制: " + upfileSizeMax);
        } catch (FileUploadBase.SizeLimitExceededException e) {
            deleteDirQuietly(requestTempDir);
            return createMsg().setParam(UPLOADFILE_R_ERROR, true)
                    .setParam(UPLOADFILE_R_SIZEMAX, upSizeMax)
                    .setParam(UPLOADFILE_R_ERRORMESSAGE, "请求总大小超过限制: " + upSizeMax);
        } catch (FileCountExceededRuntimeException e) {
            deleteDirQuietly(requestTempDir);
            return createMsg().setParam(UPLOADFILE_R_ERROR, true)
                    .setParam(UPLOADFILE_P_FILECOUNTMAX, e.maxFileCount)
                    .setParam(UPLOADFILE_R_ERRORMESSAGE, "文件数量超过限制: " + e.maxFileCount);
        } catch (FileUploadException e) {
            FileCountExceededRuntimeException countErr = findCause(e, FileCountExceededRuntimeException.class);
            deleteDirQuietly(requestTempDir);
            if (countErr != null) {
                return createMsg().setParam(UPLOADFILE_R_ERROR, true)
                        .setParam(UPLOADFILE_P_FILECOUNTMAX, countErr.maxFileCount)
                        .setParam(UPLOADFILE_R_ERRORMESSAGE, "文件数量超过限制: " + countErr.maxFileCount);
            }
            putLog("uploadFile: multipart 解析失败: " + e.getMessage(), LogLevel.WARN, "parseRequest");
            return createMsg().setParam(UPLOADFILE_R_ERROR, true)
                    .setParam(UPLOADFILE_R_FILENAME, null)
                    .setParam(UPLOADFILE_R_ERRORMESSAGE, "上传解析失败: " + e.getMessage());
        }
        if (items == null) {
            deleteDirQuietly(requestTempDir);
            return createMsg().setParam(UPLOADFILE_R_ERROR, true)
                    .setParam(UPLOADFILE_R_FILENAME, null)
                    .setParam(UPLOADFILE_R_ERRORMESSAGE, "no upload items");
        }
        TLMsg returnMsg = createMsg();
        LinkedHashMap<String, Object> datas = new LinkedHashMap<>();
        for (FileItem fileItem : items) {
            if (fileItem == null || !fileItem.isFormField())
                continue;
            String fieldName = fileItem.getFieldName();
            String value = "";
            try {
                value = fileItem.getString(charset);
            } catch (UnsupportedEncodingException e) {
                putLog("uploadFile: 读取表单字段失败 " + fieldName + " err=" + e.getMessage(),
                        LogLevel.WARN, "parseRequest");
            }
            // 同名表单字段不再静默只留最后一个：单值保持 String（兼容旧调用），多值升为 List
            Object existing = datas.get(fieldName);
            if (existing == null) {
                datas.put(fieldName, value);
            } else if (existing instanceof List) {
                ((List<Object>) existing).add(value);
            } else {
                List<Object> values = new ArrayList<>();
                values.add(existing);
                values.add(value);
                datas.put(fieldName, values);
            }
        }
        return returnMsg.setParam(UPLOADFILE_R_UPLOADITEMS, items).setParam(UPLOADFILE_R_UPLOADPARAMS, datas)
                .setParam("_uploadTempDir", requestTempDir.getPath());
    }

    private static <T extends Throwable> T findCause(Throwable t, Class<T> type) {
        Throwable cur = t;
        while (cur != null) {
            if (type.isInstance(cur))
                return type.cast(cur);
            cur = cur.getCause();
        }
        return null;
    }

    /** 解析阶段就计数文件项（表单字段不计），超过上限立即中止，不把所有文件先读进来 */
    static class FileCountExceededRuntimeException extends RuntimeException {
        final int maxFileCount;

        FileCountExceededRuntimeException(int maxFileCount) {
            super("file count exceeded: " + maxFileCount);
            this.maxFileCount = maxFileCount;
        }
    }

    static class LimitedDiskFileItemFactory extends DiskFileItemFactory {
        private final int maxFileCount;
        private final AtomicInteger fileItemCount = new AtomicInteger();

        LimitedDiskFileItemFactory(int maxFileCount) {
            this.maxFileCount = maxFileCount;
        }

        @Override
        public FileItem createItem(String fieldName, String contentType, boolean isFormField, String fileName) {
            if (!isFormField && maxFileCount > 0
                    && fileItemCount.incrementAndGet() > maxFileCount) {
                throw new FileCountExceededRuntimeException(maxFileCount);
            }
            return super.createItem(fieldName, contentType, isFormField, fileName);
        }
    }

    private TLMsg saveFile(Object fromWho, TLMsg msg) {
        List<FileItem> items = (List<FileItem>) msg.getParam(UPLOADFILE_R_UPLOADITEMS);
        if (items == null) {
            return createMsg().setParam(UPLOADFILE_R_ERROR, true)
                    .setParam(UPLOADFILE_R_ERRORMESSAGE, "no upload items");
        }
        // 无论成功、超限、校验失败还是无请求上下文：所有 FileItem（含普通表单字段）的临时文件统一清理
        try {
            return doSaveFile(msg, items);
        } finally {
            cleanupItems(items);
            Object tempDir = msg.getParam("_uploadTempDir");
            if (tempDir != null)
                deleteDirQuietly(new File(String.valueOf(tempDir)));
        }
    }

    private TLMsg doSaveFile(TLMsg msg, List<FileItem> items) {
        HashMap<String, String> fileNames = new LinkedHashMap<>();
        HashMap<String, String> saveFiles = new LinkedHashMap<>();
        Object newFileName = msg.getParam(UPLOADFILE_P_NEWFILENAME);
        // noChangeName=true 保持原文件名（此前语义反了：传 true 反而改名）；
        // 默认 false（未传）仍按原行为生成安全文件名（newFileName 指定或 autoName 加时间戳）
        boolean changeName = !msg.parseBoolean(UPLOADFILE_P_NOCHANGENAME, false);
        int fileIdx = 0;
        TLMsg returnMsg = createMsg();
        // 文件数只统计文件项：items 里还混着普通表单字段（1 文件 + 3 字段会误判成多文件，
        // 单文件被命名成 xxx_0.ext）
        int fileNums = countFileItems(items);
        // 单次上传文件数上限：必须在写盘前判定——超限整批拒绝，不能先落一部分再报错。
        // 只置标志位 + 上限值（与 fileSizeMax 同款；不要再写 "error" 文案，
        // 那会覆盖同名的 ERROR 布尔标志，parseBoolean 读回 false）
        int maxCount = resolveFileCountMax(fileCountMax, msg.getParam(UPLOADFILE_P_FILECOUNTMAX));
        if (maxCount > 0 && fileNums > maxCount) {
            return returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                    .setParam(UPLOADFILE_P_FILECOUNTMAX, maxCount)
                    .setParam(UPLOADFILE_R_ERRORMESSAGE, "文件数量超过限制: " + maxCount);
        }
        // 本次新写入的文件 + 被覆盖旧文件的备份：任一失败时回滚（删新建、恢复旧文件）
        List<File> written = new ArrayList<>();
        List<File[]> backups = new ArrayList<>();
        String[] allowedFileTypes = resolveFileTypes(msg);
        boolean allowDangerous = resolveBooleanParam(allowDangerousExtensions, msg.getParam(UPLOADFILE_P_ALLOWDANGEROUS));
        if (containsNulInNewName(newFileName)) {
            return returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                    .setParam(UPLOADFILE_R_ERRORMESSAGE, "invalid character in newFileName");
        }

        String filepath = resolveStringParam(filePath, msg.getParam(UPLOADFILE_P_FILEPATH));
        if (filepath == null || filepath.trim().isEmpty())
            filepath = "data/uploads";
        HttpServletRequest request = getRequest();
        if (request == null) {
            return returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                    .setParam(UPLOADFILE_R_ERRORMESSAGE, "no request context");
        }
        ServletContext ctx = request.getServletContext();
        String uploadRootPath = resolveStringParam(uploadRoot, msg.getParam(UPLOADFILE_P_UPLOADROOT));
        File targetDir;
        String targetCanonicalPath;
        if (uploadRootPath != null) {
            File root = new File(uploadRootPath);
            if (!root.isAbsolute())
                root = new File(System.getProperty("user.dir"), uploadRootPath);
            String rootCanonical;
            try {
                rootCanonical = root.getCanonicalPath();
            } catch (IOException e) {
                return returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                        .setParam(UPLOADFILE_P_FILEPATH, "canonical path error")
                        .setParam(UPLOADFILE_R_ERRORMESSAGE, "uploadRoot canonical path error");
            }
            Path rootPath = root.toPath().toAbsolutePath().normalize();
            Path supplied = Paths.get(filepath);
            Path targetPath = supplied.isAbsolute() ? supplied : rootPath.resolve(supplied);
            targetDir = targetPath.toFile();
            try {
                String candidateCanonical = targetDir.getCanonicalPath();
                if (!isPathInside(candidateCanonical, rootCanonical)) {
                    return returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                            .setParam(UPLOADFILE_P_FILEPATH, "outside uploadRoot")
                            .setParam(UPLOADFILE_R_ERRORMESSAGE, "target path outside uploadRoot");
                }
            } catch (IOException e) {
                return returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                        .setParam(UPLOADFILE_P_FILEPATH, "canonical path error");
            }
            if (!targetDir.exists() && !targetDir.mkdirs()) {
                return returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                        .setParam(UPLOADFILE_P_FILEPATH, "mkdir failed");
            }
            try {
                targetCanonicalPath = targetDir.getCanonicalPath();
                if (!isPathInside(targetCanonicalPath, rootCanonical)) {
                    return returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                            .setParam(UPLOADFILE_P_FILEPATH, "outside uploadRoot")
                            .setParam(UPLOADFILE_R_ERRORMESSAGE, "target path outside uploadRoot");
                }
            } catch (IOException e) {
                return returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                        .setParam(UPLOADFILE_P_FILEPATH, "canonical path error");
            }
        } else {
            File fp = new File(filepath);
            String realPath;
            if (fp.isAbsolute()) {
                realPath = fp.getPath();
            } else if (filepath.startsWith("/") || filepath.startsWith("\\")) {
                // 以 / 开头按 webapp 相对路径解析（旧行为）；拿不到真实路径再回退启动目录
                realPath = ctx == null ? null : ctx.getRealPath(filepath);
                if (realPath == null)
                    realPath = new File(System.getProperty("user.dir"), filepath.substring(1)).getPath();
            } else {
                // 无前导 / 的相对路径按进程 CWD 解析，默认 data/uploads 因此落在 webapp 之外
                realPath = new File(System.getProperty("user.dir"), filepath).getPath();
            }
            targetDir = new File(realPath);
            if (!targetDir.exists() && !targetDir.mkdirs()) {
                return returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                        .setParam(UPLOADFILE_P_FILEPATH, "mkdir failed");
            }
            try {
                targetCanonicalPath = targetDir.getCanonicalPath();
            } catch (IOException e) {
                return returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                        .setParam(UPLOADFILE_P_FILEPATH, "canonical path error");
            }
        }
        String backupDirPath = resolveStringParam(backupDir, msg.getParam(UPLOADFILE_P_BACKUPDIR));

        for (FileItem fileItem : items) {
            if (fileItem == null || fileItem.isFormField())
                continue;
            String fieldName = fileItem.getFieldName();
            String originalFileName = fileItem.getName();
            if (containsNul(originalFileName)) {
                return failWithRollback(returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                        .setParam(UPLOADFILE_R_ERRORMESSAGE, "invalid character in file name"), written, backups);
            }
            String fileName = sanitizeFileName(originalFileName);
            // 如果净化后文件名为空，使用默认名
            if (fileName == null || fileName.isEmpty()) {
                fileName = "unnamed_" + uniqueTimestamp();
            }
            String fileType = fileItem.getContentType();
            String type = extensionOf(fileName);
            String baseWithoutExt = type.isEmpty() ? fileName
                    : fileName.substring(0, fileName.length() - type.length() - 1);

            // --- 文件名生成逻辑 ---
            if (changeName) {
                if (newFileName != null) {
                    String candidate = null;
                    if (newFileName instanceof String) {
                        String base = sanitizeFileName((String) newFileName);
                        if (base != null && !base.isEmpty()) {
                            String baseWithSuffix = fileNums == 1 ? base : base + "_" + fileIdx;
                            candidate = appendExtension(baseWithSuffix, type);
                        }
                    } else if (newFileName instanceof List) {
                        List<?> list = (List<?>) newFileName;
                        if (fileIdx < list.size() && list.get(fileIdx) != null) {
                            String base = sanitizeFileName(String.valueOf(list.get(fileIdx)));
                            if (base != null && !base.isEmpty())
                                candidate = appendExtension(base, type);
                        }
                    }
                    fileName = candidate != null ? candidate : autoName(baseWithoutExt, type);
                } else {
                    fileName = autoName(baseWithoutExt, type);
                }
            }
            // 最终文件名只保留文件名部分（无路径）并再次净化
            fileName = sanitizeFileName(new File(fileName).getName());
            if (fileName == null || fileName.isEmpty())
                fileName = "unnamed_" + uniqueTimestamp();

            // --- 文件类型检查：消息参数优先，未传时用模块配置（模块级 fileTypes 此前从未生效） ---
            if (allowedFileTypes != null && allowedFileTypes.length > 0) {
                if (!ifFileTypePermit(allowedFileTypes, fileType)) {
                    return failWithRollback(returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                            .setParam(UPLOADFILE_R_FILETYPE, fileType)
                            .setParam(UPLOADFILE_R_ERRORMESSAGE, "文件类型不允许"), written, backups);
                }
                if (!extensionPermitted(fileName, allowedFileTypes)) {
                    return failWithRollback(returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                            .setParam(UPLOADFILE_R_FILETYPE, fileType)
                            .setParam(UPLOADFILE_R_ERRORMESSAGE, "文件扩展名与允许类型不一致"), written, backups);
                }
                if (!contentSignaturePermitted(fileItem, normalizeMime(fileType))) {
                    return failWithRollback(returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                            .setParam(UPLOADFILE_R_FILETYPE, fileType)
                            .setParam(UPLOADFILE_R_ERRORMESSAGE, "文件内容与 Content-Type 不一致"), written, backups);
                }
            }
            // 基于文件名后缀二次校验：任一扩展名命中危险列表即拒绝（shell.jsp.png 不能只看 png）
            if (!allowDangerous && (isDangerousExtension(originalFileName) || isDangerousExtension(fileName))) {
                return failWithRollback(returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                        .setParam(UPLOADFILE_R_FILETYPE, "forbidden")
                        .setParam(UPLOADFILE_R_ERRORMESSAGE, "危险文件扩展名"), written, backups);
            }

            // --- 路径验证与保存 ---
            File file = new File(targetDir, fileName);
            String saveFilename = file.getPath();
            File tmpWrite = new File(targetDir, ".upload_" + UUID.randomUUID().toString().replace("-", "") + ".tmp");
            try {
                // 验证最终路径是否在目标目录内
                String fileCanonicalPath = file.getCanonicalPath();
                if (!isPathInside(fileCanonicalPath, targetCanonicalPath)) {
                    // 如果不在目标目录内，拒绝保存
                    return failWithRollback(returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                            .setParam(UPLOADFILE_R_FILENAME, fileName)
                            .setParam(UPLOADFILE_R_ERRORMESSAGE, "Invalid file path"), written, backups);
                }
                // 覆盖已有文件前先复制备份到上传目录之外的备份目录：后续任一文件失败时可恢复旧内容，
                // 且备份不会暴露在 web/静态上传目录中
                if (file.exists()) {
                    if (!file.isFile()) {
                        return failWithRollback(returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                                .setParam(UPLOADFILE_R_FILENAME, fileName)
                                .setParam(UPLOADFILE_R_ERRORMESSAGE, "target is not a regular file"), written, backups);
                    }
                    File backupDirFile = resolveBackupDir(backupDirPath);
                    if (!backupDirFile.exists() && !backupDirFile.mkdirs()) {
                        return failWithRollback(returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                                .setParam(UPLOADFILE_R_FILENAME, fileName)
                                .setParam(UPLOADFILE_R_ERRORMESSAGE, "backup dir create failed"), written, backups);
                    }
                    File backup = new File(backupDirFile,
                            UUID.randomUUID().toString().replace("-", "") + ".bak");
                    try {
                        Files.copy(file.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    } catch (IOException be) {
                        return failWithRollback(returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                                .setParam(UPLOADFILE_R_FILENAME, fileName)
                                .setParam(UPLOADFILE_R_ERRORMESSAGE, "backup failed"), written, backups);
                    }
                    backups.add(new File[]{file, backup});
                } else {
                    written.add(file);
                }
                // 先写临时文件再原子替换目标：避免写失败留下半截文件，并降低目标竞态窗口
                fileItem.write(tmpWrite);
                try {
                    Files.move(tmpWrite.toPath(), file.toPath(),
                            StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException am) {
                    Files.move(tmpWrite.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
                String key = fieldName;
                int suffix = 1;
                while (fileNames.containsKey(key))
                    key = fieldName + "_" + (suffix++);
                fileNames.put(key, fileName);
                saveFiles.put(key, saveFilename);
                fileIdx++;
            } catch (Exception e) {
                putLog("uploadFile: 保存文件失败 " + fileName + " err=" + e.getMessage(),
                        LogLevel.ERROR, "doSaveFile");
                return failWithRollback(returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                        .setParam(UPLOADFILE_R_FILENAME, fileName)
                        .setParam(UPLOADFILE_R_ERRORMESSAGE, "save failed"), written, backups);
            } finally {
                if (tmpWrite.exists())
                    tmpWrite.delete();
            }
        }
        // 全部成功：删除旧文件备份
        deleteBackups(backups);
        return returnMsg.setParam(UPLOADFILE_R_FILENAMES, fileNames)
                .setParam(UPLOADFILE_R_SAVEFILES, saveFiles);
    }

    private TLMsg failWithRollback(TLMsg returnMsg, List<File> written, List<File[]> backups) {
        List<String> retained = rollbackFiles(written, backups);
        if (retained != null && !retained.isEmpty()) {
            returnMsg.setParam(UPLOADFILE_R_BACKUPPATHS, retained);
            if (retained.size() == 1)
                returnMsg.setParam(UPLOADFILE_R_BACKUPPATH, retained.get(0));
        }
        return returnMsg;
    }

    private static boolean isPathInside(String targetCanonical, String rootCanonical) {
        if (targetCanonical == null || rootCanonical == null)
            return false;
        if (targetCanonical.equals(rootCanonical))
            return true;
        String prefix = rootCanonical.endsWith(File.separator)
                ? rootCanonical : rootCanonical + File.separator;
        return targetCanonical.startsWith(prefix);
    }

    private File resolveBackupDir(String configured) {
        File dir;
        if (configured != null && !configured.trim().isEmpty()) {
            dir = new File(configured.trim());
            if (!dir.isAbsolute())
                dir = new File(System.getProperty("user.dir"), configured.trim());
        } else {
            dir = new File(System.getProperty("java.io.tmpdir"), "tlobject_upload_backups");
        }
        return dir;
    }

    private static void deleteDirQuietly(File dir) {
        if (dir == null || !dir.exists()) return;
        File[] cs = dir.listFiles();
        if (cs != null) {
            for (File c : cs) {
                if (c != null && c.exists()) c.delete();
            }
        }
        dir.delete();
    }

    private static String uniqueTimestamp() {
        long seq = AUTO_NAME_SEQ.incrementAndGet() % 10000;
        return TLDateUtils.getNowDateStr("yyyyMMddHHmmssSSS") + "_" + String.format("%04d", seq);
    }

    private static String autoName(String baseName, String type) {
        String suffix = uniqueTimestamp();
        if (type != null && !type.isEmpty())
            return baseName + "_" + suffix + "." + type;
        return baseName + "_" + suffix;
    }

    /** 清理全部 FileItem（文件 + 表单字段）的临时文件 */
    private static void cleanupItems(List<FileItem> items) {
        if (items == null)
            return;
        for (FileItem item : items) {
            if (item == null) continue;
            try { item.delete(); } catch (Exception ignored) { }
        }
    }

    /** 回滚本批次已写盘内容：删除新建文件，恢复被覆盖旧文件；恢复失败的备份保留并返回路径 */
    List<String> rollbackFiles(List<File> written, List<File[]> backups) {
        List<String> retained = new ArrayList<>();
        if (written != null) {
            for (File f : written) {
                try {
                    if (f != null && f.exists() && !f.delete()) {
                        putLog("uploadFile: 回滚删除新建文件失败: " + f, LogLevel.WARN, "rollbackFiles");
                    }
                } catch (Exception e) {
                    putLog("uploadFile: 回滚删除新建文件异常: " + f + " err=" + e.getMessage(),
                            LogLevel.WARN, "rollbackFiles");
                }
            }
        }
        if (backups != null) {
            for (int i = backups.size() - 1; i >= 0; i--) {
                File[] pair = backups.get(i);
                if (pair == null || pair.length < 2 || pair[0] == null || pair[1] == null)
                    continue;
                File target = pair[0];
                File backup = pair[1];
                if (!backup.exists())
                    continue;
                boolean restored = false;
                try {
                    Files.move(backup.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    restored = true;
                } catch (Exception moveError) {
                    // move 失败（Windows 占用/跨盘等）时再尝试 copy；无论哪种失败都不能删除旧文件备份
                    try {
                        Files.copy(backup.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                        restored = true;
                        if (!backup.delete()) {
                            putLog("uploadFile: 旧文件已恢复但备份删除失败: " + backup,
                                    LogLevel.WARN, "rollbackFiles");
                        }
                    } catch (Exception copyError) {
                        putLog("uploadFile: 回滚恢复旧文件失败，已保留备份 target=" + target
                                + " backup=" + backup + " err=" + copyError.getMessage(),
                                LogLevel.ERROR, "rollbackFiles");
                        retained.add(backup.getAbsolutePath());
                    }
                }
                if (!restored && !retained.contains(backup.getAbsolutePath())) {
                    // 防御性分支（正常不会走到）
                    retained.add(backup.getAbsolutePath());
                }
            }
        }
        return retained;
    }

    private void deleteBackups(List<File[]> backups) {
        if (backups == null)
            return;
        for (File[] pair : backups) {
            if (pair != null && pair.length > 1 && pair[1] != null) {
                File backup = pair[1];
                try {
                    if (backup.exists() && !backup.delete()) {
                        putLog("uploadFile: 删除备份文件失败: " + backup, LogLevel.WARN, "deleteBackups");
                    }
                } catch (Exception e) {
                    putLog("uploadFile: 删除备份文件异常: " + backup + " err=" + e.getMessage(),
                            LogLevel.WARN, "deleteBackups");
                }
            }
        }
    }

    private TLMsg upload(Object fromWho, TLMsg msg) {
        TLMsg returnMsg = parseRequest(fromWho, msg);
        if (returnMsg.getParam(UPLOADFILE_R_ERROR) != null)
            return returnMsg;
        List<FileItem> items = (List<FileItem>) returnMsg.getParam(UPLOADFILE_R_UPLOADITEMS);
        // 不污染调用方 msg：用副本承载 saveFile 的 items/tempDir 参数
        TLMsg saveMsg = createMsg().copyFrom(msg);
        saveMsg.setAction(UPLOADFILE_SAVEFILE);
        saveMsg.setParam(UPLOADFILE_R_UPLOADITEMS, items);
        saveMsg.setParam("_uploadTempDir", returnMsg.getParam("_uploadTempDir"));
        TLMsg sreturnMsg = saveFile(fromWho, saveMsg);
        return sreturnMsg.setParam(UPLOADFILE_R_UPLOADPARAMS, returnMsg.getParam(UPLOADFILE_R_UPLOADPARAMS));
    }

    /** 统计 items 中的文件项数量（普通表单字段不计）。 */
    static int countFileItems(List<FileItem> items) {
        int n = 0;
        if (items == null) return 0;
        for (FileItem item : items) {
            if (item != null && !item.isFormField()) n++;
        }
        return n;
    }

    /** 解析单次上传文件数上限：请求参数优先（Number 或字符串），其次模块配置；<=0 表示不限。 */
    static int resolveFileCountMax(int moduleMax, Object msgParam) {
        int max = moduleMax;
        if (msgParam instanceof Number)
            max = ((Number) msgParam).intValue();
        else if (msgParam != null) {
            try { max = Integer.parseInt(String.valueOf(msgParam).trim()); }
            catch (NumberFormatException ignored) { }
        }
        return max;
    }

    /**
     * 生效的文件类型白名单：消息参数优先（TLWUploadInInterface/webui 会传），
     * 未传时回退模块自身配置的 fileTypes（此前该配置被静默忽略）。
     */
    String[] resolveFileTypes(TLMsg msg) {
        Object msgTypes = msg == null ? null : msg.getParam(UPLOADFILE_P_FILETYPES);
        if (msgTypes instanceof String) {
            String s = ((String) msgTypes).trim();
            return s.isEmpty() ? fileTypes : s.split(FENHAO);
        }
        if (msgTypes instanceof String[])      // 代码调用方直接传数组
            return (String[]) msgTypes;
        return fileTypes;
    }

    private static String resolveStringParam(String moduleValue, Object msgValue) {
        if (msgValue != null) {
            String s = String.valueOf(msgValue).trim();
            if (!s.isEmpty())
                return s;
        }
        if (moduleValue != null) {
            String s = moduleValue.trim();
            if (!s.isEmpty())
                return s;
        }
        return null;
    }

    private static boolean resolveBooleanParam(boolean moduleValue, Object msgValue) {
        if (msgValue instanceof Boolean)
            return (Boolean) msgValue;
        if (msgValue != null) {
            String s = String.valueOf(msgValue).trim();
            if (!s.isEmpty())
                return Boolean.parseBoolean(s);
        }
        return moduleValue;
    }

    private static boolean containsNul(String s) {
        return s != null && s.indexOf('\0') >= 0;
    }

    private static boolean containsNulInNewName(Object newFileName) {
        if (newFileName == null)
            return false;
        if (newFileName instanceof String)
            return containsNul((String) newFileName);
        if (newFileName instanceof List) {
            for (Object item : (List<?>) newFileName) {
                if (item != null && containsNul(String.valueOf(item)))
                    return true;
            }
        }
        return false;
    }

    private static String extensionOf(String fileName) {
        if (fileName == null)
            return "";
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1)
            return "";
        return fileName.substring(dot + 1);
    }

    private static String appendExtension(String base, String type) {
        if (type == null || type.isEmpty())
            return base;
        return base + "." + type;
    }

    private static String normalizeMime(String type) {
        if (type == null)
            return "";
        String s = type.trim().toLowerCase(Locale.ROOT);
        int semi = s.indexOf(';');
        if (semi >= 0)
            s = s.substring(0, semi).trim();
        return s;
    }

    private boolean ifFileTypePermit(String[] fileTypes, String filetyp) {
        String normalized = normalizeMime(filetyp);
        if (normalized.isEmpty())
            return false;
        for (int i = 0; i < fileTypes.length; i++) {
            if (normalizeMime(fileTypes[i]).equals(normalized))
                return true;
        }
        return false;
    }

    /** 已知 MIME 类型 -> 允许扩展名（用于白名单与扩展名一致性校验；未知 MIME 跳过扩展名约束） */
    private static final Map<String, String[]> MIME_EXTENSIONS = new HashMap<>();

    static {
        MIME_EXTENSIONS.put("image/jpeg", new String[]{"jpg", "jpeg", "jpe"});
        MIME_EXTENSIONS.put("image/png", new String[]{"png"});
        MIME_EXTENSIONS.put("image/gif", new String[]{"gif"});
        MIME_EXTENSIONS.put("image/bmp", new String[]{"bmp"});
        MIME_EXTENSIONS.put("image/x-ms-bmp", new String[]{"bmp"});
        MIME_EXTENSIONS.put("image/webp", new String[]{"webp"});
        MIME_EXTENSIONS.put("image/tiff", new String[]{"tif", "tiff"});
        MIME_EXTENSIONS.put("application/pdf", new String[]{"pdf"});
        MIME_EXTENSIONS.put("application/zip", new String[]{"zip"});
        MIME_EXTENSIONS.put("application/x-zip-compressed", new String[]{"zip"});
        MIME_EXTENSIONS.put("application/java-archive", new String[]{"jar"});
        MIME_EXTENSIONS.put("text/plain", new String[]{"txt", "text", "log"});
        MIME_EXTENSIONS.put("text/csv", new String[]{"csv"});
        MIME_EXTENSIONS.put("application/json", new String[]{"json"});
        MIME_EXTENSIONS.put("text/json", new String[]{"json"});
        MIME_EXTENSIONS.put("application/xml", new String[]{"xml"});
        MIME_EXTENSIONS.put("text/xml", new String[]{"xml"});
        MIME_EXTENSIONS.put("text/html", new String[]{"html", "htm"});
    }

    private static boolean extensionPermitted(String fileName, String[] allowedTypes) {
        String ext = extensionOf(fileName).toLowerCase(Locale.ROOT);
        Set<String> exts = new HashSet<>();
        boolean hasUnknown = false;
        for (String t : allowedTypes) {
            String mime = normalizeMime(t);
            if (mime.isEmpty())
                continue;
            String[] mapped = MIME_EXTENSIONS.get(mime);
            if (mapped == null) {
                hasUnknown = true;
                continue;
            }
            for (String e : mapped)
                exts.add(e);
        }
        if (exts.isEmpty() || hasUnknown)
            return true;
        return !ext.isEmpty() && exts.contains(ext);
    }

    private static boolean contentSignaturePermitted(FileItem fileItem, String mime) {
        if (mime == null || mime.isEmpty())
            return false;
        if (!hasMagicSignature(mime))
            return true;
        byte[] head = readHead(fileItem, 16);
        return head != null && matchesMagic(head, mime);
    }

    private static byte[] readHead(FileItem fileItem, int max) {
        try (InputStream in = fileItem.getInputStream()) {
            byte[] buf = new byte[max];
            int off = 0;
            while (off < buf.length) {
                int r = in.read(buf, off, buf.length - off);
                if (r < 0)
                    break;
                off += r;
            }
            return Arrays.copyOf(buf, off);
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean hasMagicSignature(String mime) {
        switch (mime) {
            case "image/jpeg":
            case "image/png":
            case "image/gif":
            case "image/bmp":
            case "image/x-ms-bmp":
            case "image/webp":
            case "image/tiff":
            case "application/pdf":
            case "application/zip":
            case "application/x-zip-compressed":
            case "application/gzip":
            case "application/x-gzip":
                return true;
            default:
                return false;
        }
    }

    private static boolean matchesMagic(byte[] head, String mime) {
        switch (mime) {
            case "image/jpeg":
                return head.length >= 3 && (head[0] & 0xFF) == 0xFF
                        && (head[1] & 0xFF) == 0xD8 && (head[2] & 0xFF) == 0xFF;
            case "image/png":
                return head.length >= 8 && (head[0] & 0xFF) == 0x89 && head[1] == 0x50
                        && head[2] == 0x4E && head[3] == 0x47 && head[4] == 0x0D
                        && head[5] == 0x0A && head[6] == 0x1A && head[7] == 0x0A;
            case "image/gif":
                return startsWithAscii(head, "GIF87a") || startsWithAscii(head, "GIF89a");
            case "image/bmp":
            case "image/x-ms-bmp":
                return startsWithAscii(head, "BM");
            case "image/webp":
                return head.length >= 12 && asciiAt(head, 0, "RIFF") && asciiAt(head, 8, "WEBP");
            case "image/tiff":
                return head.length >= 4 && ((head[0] == 'I' && head[1] == 'I'
                        && head[2] == 42 && head[3] == 0)
                        || (head[0] == 'M' && head[1] == 'M' && head[2] == 0 && head[3] == 42));
            case "application/pdf":
                return startsWithAscii(head, "%PDF-");
            case "application/zip":
            case "application/x-zip-compressed":
                return head.length >= 4 && head[0] == 0x50 && head[1] == 0x4B
                        && ((head[2] == 0x03 && head[3] == 0x04)
                        || (head[2] == 0x05 && head[3] == 0x06)
                        || (head[2] == 0x07 && head[3] == 0x08));
            case "application/gzip":
            case "application/x-gzip":
                return head.length >= 2 && (head[0] & 0xFF) == 0x1F && (head[1] & 0xFF) == 0x8B;
            default:
                return true;
        }
    }

    private static boolean startsWithAscii(byte[] data, String prefix) {
        return asciiAt(data, 0, prefix);
    }

    private static boolean asciiAt(byte[] data, int offset, String prefix) {
        if (data == null || prefix == null || offset < 0 || offset + prefix.length() > data.length)
            return false;
        for (int i = 0; i < prefix.length(); i++) {
            if ((data[offset + i] & 0xFF) != (prefix.charAt(i) & 0xFF))
                return false;
        }
        return true;
    }

    private static final String[] DANGEROUS_EXTENSIONS = {
            "exe", "sh", "bat", "cmd", "com", "dll", "so", "js", "jsp", "jspx", "php", "asp", "aspx",
            "war", "jar", "html", "htm", "svg", "svgz", "xhtml", "mhtml"
    };

    private boolean isDangerousExtension(String fileName) {
        if (fileName == null) return false;
        // 不能只看最后一个扩展名：shell.jsp.png / shell.jsp;.png / shell.jsp%00.png
        // 在老容器上仍可能按 jsp 执行。拆开所有段，任一段命中即拒绝。
        String normalized = fileName.replace(';', '.').replace("%00", ".")
                .toLowerCase(java.util.Locale.ROOT);
        for (String part : normalized.split("\\.")) {
            String p = part.trim();
            if (p.isEmpty()) continue;
            for (String dangerous : DANGEROUS_EXTENSIONS) {
                if (p.equals(dangerous)) return true;
            }
        }
        return false;
    }

    /**
     * 净化文件名：只剥离 Windows 盘符前缀，替换路径分隔符/非法字符/控制字符，
     * 去掉 parent 引用和尾部点/空格，Windows 保留设备名前加下划线；保留中文等 Unicode 文件名。
     */
    private String sanitizeFileName(String name) {
        if (name == null || name.isEmpty())
            return name;
        String cleanName = name;
        // 仅当开头是 Windows 盘符时才剥离，不能截断 foo.bar:baz 这类含冒号的正常名字
        if (cleanName.length() >= 2 && Character.isLetter(cleanName.charAt(0))
                && cleanName.charAt(1) == ':') {
            cleanName = cleanName.substring(2);
        }
        cleanName = cleanName.replace('/', '_').replace('\\', '_');
        StringBuilder sb = new StringBuilder(cleanName.length());
        for (int i = 0; i < cleanName.length(); i++) {
            char c = cleanName.charAt(i);
            if (c == ':' || c == '*' || c == '?' || c == '"' || c == '<' || c == '>'
                    || c == '|' || Character.isISOControl(c)) {
                sb.append('_');
            } else {
                sb.append(c);
            }
        }
        cleanName = sb.toString();
        // 移除 parent 路径引用
        while (cleanName.contains(".."))
            cleanName = cleanName.replace("..", "_");
        cleanName = cleanName.trim();
        // Windows 会截断尾部点/空格，统一去掉避免歧义
        while (cleanName.endsWith(".") || cleanName.endsWith(" "))
            cleanName = cleanName.substring(0, cleanName.length() - 1);
        if (cleanName.isEmpty())
            return cleanName;
        String base = cleanName;
        int dot = cleanName.indexOf('.');
        if (dot >= 0)
            base = cleanName.substring(0, dot);
        String upper = base.trim().toUpperCase(Locale.ROOT);
        boolean reserved = upper.equals("CON") || upper.equals("PRN") || upper.equals("AUX")
                || upper.equals("NUL")
                || (upper.length() == 4 && (upper.startsWith("COM") || upper.startsWith("LPT"))
                && upper.charAt(3) >= '1' && upper.charAt(3) <= '9');
        if (reserved)
            cleanName = "_" + cleanName;
        return cleanName;
    }

}
