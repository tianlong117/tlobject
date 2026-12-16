package cn.tianlong.tlobject.servletutils.utils;

import cn.tianlong.tlobject.base.TLBaseModule;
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
import java.io.UnsupportedEncodingException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
        if (params == null || params.isEmpty())
            return;
        if (params.get(CHARSET) != null && !params.get(CHARSET).isEmpty())
            charset = params.get(CHARSET);
        if (params.get(UPLOADFILE_P_FILETYPES) != null && !params.get(UPLOADFILE_P_FILETYPES).isEmpty())
            fileTypes = params.get(UPLOADFILE_P_FILETYPES).split(FENHAO);
        if (params.get(UPLOADFILE_P_FILEPATH) != null && !params.get(UPLOADFILE_P_FILEPATH).isEmpty())
            filePath = params.get(UPLOADFILE_P_FILEPATH);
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
            putLog("uploadFile: 设置编码失败 " + charset, LogLevel.WARN, "parseRequest");
        }
        ServletContext ctx = request.getServletContext();// 获取上下文应用
        DiskFileItemFactory factory = new DiskFileItemFactory();// 自动导入类 使用工具 commons-fileupload
        File repository = (File) ctx.getAttribute("javax.servlet.context.tempdir");// 获取临时文件的存储路径
        if (repository == null)
            repository = new File(System.getProperty("java.io.tmpdir"));
        // 每次请求独立临时目录：解析中途失败/超限时可整目录清理，不会误删其它并发请求的临时文件
        File requestTempDir = new File(repository,
                "upload_" + UUID.randomUUID().toString().replace("-", ""));
        if (!requestTempDir.exists()) requestTempDir.mkdirs();
        factory.setRepository(requestTempDir);// 设置本次请求的仓库
        ServletFileUpload handler = new ServletFileUpload(factory);// 实例化 servletFileupload 上传
        // 参数可能来自 XML 配置（TLWUploadInInterface 传的是 String）或 webui（int）：
        // 直接 (int) 强转对 String 会 CCE；用 long 防大文件配置溢出
        long upfileSizeMax = resolveLongParam(fileSizeMax, msg.getParam(UPLOADFILE_P_FILESIZE));
        if (upfileSizeMax > 0)
            handler.setFileSizeMax(upfileSizeMax);
        // 整个请求总大小上限：在完整 parseRequest 之前生效，避免"先塞满临时盘再被文件数限制拒绝"
        long upSizeMax = resolveLongParam(sizeMax, msg.getParam(UPLOADFILE_P_SIZEMAX));
        if (upSizeMax <= 0 && upfileSizeMax > 0) {
            int boundCount = resolveFileCountMax(fileCountMax, msg.getParam(UPLOADFILE_P_FILECOUNTMAX));
            if (boundCount > 0) {
                // 未显式配 sizeMax 时有界上限：单文件上限 * 文件数上限（溢出饱和），避免无限总大小
                upSizeMax = upfileSizeMax > Long.MAX_VALUE / boundCount
                        ? Long.MAX_VALUE : upfileSizeMax * boundCount;
            }
        }
        if (upSizeMax > 0)
            handler.setSizeMax(upSizeMax);
        List<FileItem> items = null;
        try {
            items = handler.parseRequest(request);
        } catch (FileUploadBase.FileSizeLimitExceededException e) {
            deleteDirQuietly(requestTempDir);
            return createMsg().setParam(UPLOADFILE_R_ERROR, true).setParam(UPLOADFILE_R_FILESIZEMAX, upfileSizeMax);
        } catch (FileUploadBase.SizeLimitExceededException e) {
            deleteDirQuietly(requestTempDir);
            return createMsg().setParam(UPLOADFILE_R_ERROR, true).setParam(UPLOADFILE_R_SIZEMAX, upSizeMax);
        } catch (FileUploadException e) {
            e.printStackTrace();
            deleteDirQuietly(requestTempDir);
        }
        if (items == null) {
            deleteDirQuietly(requestTempDir);
            return createMsg().setParam(UPLOADFILE_R_ERROR, true).setParam(UPLOADFILE_R_FILENAME, null);
        }
        TLMsg returnMsg = createMsg();
        HashMap<String, Object> datas = new HashMap<>();
        for (FileItem fileItem : items) {
            if (fileItem.isFormField()) {
                String fieldName = fileItem.getFieldName();
                String value = "";
                try {
                    value = fileItem.getString(charset);
                } catch (UnsupportedEncodingException e) {
                    e.printStackTrace();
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
        }
        return returnMsg.setParam(UPLOADFILE_R_UPLOADITEMS, items).setParam(UPLOADFILE_R_UPLOADPARAMS, datas)
                .setParam("_uploadTempDir", requestTempDir.getPath());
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
        boolean changeName = msg.parseBoolean(UPLOADFILE_P_NOCHANGENAME, true);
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
                    .setParam(UPLOADFILE_P_FILECOUNTMAX, maxCount);
        }
        // 本次新写入的文件 + 被覆盖旧文件的备份：任一失败时回滚（删新建、恢复旧文件）
        List<File> written = new ArrayList<>();
        List<File[]> backups = new ArrayList<>();

        String filepath = (String) msg.getParam(UPLOADFILE_P_FILEPATH);
        if (filepath == null) {
            filepath = this.filePath;
        }
        HttpServletRequest request = getRequest();
        if (request == null) {
            return returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                    .setParam(UPLOADFILE_R_ERRORMESSAGE, "no request context");
        }
        ServletContext ctx = request.getServletContext();
        File fp = new File(filepath);
        String realPath;
        if (fp.isAbsolute()) {
            realPath = fp.getPath();
        } else if (filepath.startsWith("/") || filepath.startsWith("\\")) {
            // 以 / 开头按 webapp 相对路径解析（旧行为）；拿不到真实路径再回退启动目录
            realPath = ctx.getRealPath(filepath);
            if (realPath == null)
                realPath = new File(System.getProperty("user.dir"), filepath.substring(1)).getPath();
        } else {
            // 无前导 / 的相对路径按进程 CWD 解析，默认 data/uploads 因此落在 webapp 之外
            realPath = new File(System.getProperty("user.dir"), filepath).getPath();
        }
        File targetDir = new File(realPath);
        if (!targetDir.exists()) {
            if (!targetDir.mkdirs()) {
                return returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                        .setParam(UPLOADFILE_P_FILEPATH, "mkdir failed");
            }
        }
        // 获取目标目录的规范路径（用于验证）
        String targetCanonicalPath;
        try {
            targetCanonicalPath = targetDir.getCanonicalPath();
        } catch (IOException e) {
            return returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                    .setParam(UPLOADFILE_P_FILEPATH, "canonical path error");
        }

        for (FileItem fileItem : items) {
            if (!fileItem.isFormField()) {
                String fieldName = fileItem.getFieldName();
                String originalFileName = fileItem.getName();
                String fileName = sanitizeFileName(originalFileName);
                // 如果净化后文件名为空，使用默认名
                if (fileName == null || fileName.isEmpty()) {
                    fileName = "unnamed_" + uniqueTimestamp();
                }
                String fileType = fileItem.getContentType();

                // --- 文件名生成逻辑 ---
                if (changeName) {
                    String type = StringUtils.substringAfterLast(fileName, ".");
                    if (newFileName != null) {
                        if (newFileName instanceof String) {
                            if (fileNums == 1) {
                                fileName = newFileName + "." + type;
                            } else {
                                fileName = newFileName + "_" + fileIdx + "." + type;
                            }
                        } else if (newFileName instanceof ArrayList) {
                            ArrayList<?> list = (ArrayList<?>) newFileName;
                            if (fileIdx < list.size() && list.get(fileIdx) != null)
                                fileName = list.get(fileIdx) + "." + type;
                            else
                                fileName = autoName(fileName, type);
                        } else {
                            fileName = autoName(fileName, type);
                        }
                    } else {
                        if (fileName.indexOf("/") != -1) {
                            fileName = StringUtils.substringAfterLast(fileName, "/");
                        }
                        if (fileName.indexOf("\\") != -1) {
                            fileName = StringUtils.substringAfterLast(fileName, "\\");
                        }
                        if (fileName.indexOf(".") != -1) {
                            fileName = StringUtils.substringBeforeLast(fileName, ".");
                        }
                        fileName = autoName(fileName, type);
                    }
                }
                // 最终文件名只保留文件名部分（无路径）
                fileName = new File(fileName).getName(); // 再次净化，确保无路径分隔符
                if (fileName == null || fileName.isEmpty())
                    fileName = "unnamed_" + uniqueTimestamp();

                // --- 文件类型检查：消息参数优先，未传时用模块配置（模块级 fileTypes 此前从未生效） ---
                String[] fileTypes = resolveFileTypes(msg);
                if (fileTypes != null && fileTypes.length > 0 && !ifFileTypePermit(fileTypes, fileType)) {
                    rollbackFiles(written, backups);
                    return returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                            .setParam(UPLOADFILE_R_FILETYPE, fileType);
                }
                // 基于文件名后缀二次校验：任一扩展名命中危险列表即拒绝（shell.jsp.png 不能只看 png）
                if (fileName != null && isDangerousExtension(fileName)) {
                    rollbackFiles(written, backups);
                    return returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                            .setParam(UPLOADFILE_R_FILETYPE, "forbidden");
                }

                // --- 路径验证与保存 ---
                String saveFilename = realPath + File.separator + fileName;
                File file = new File(saveFilename);
                try {
                    // 验证最终路径是否在目标目录内
                    String fileCanonicalPath = file.getCanonicalPath();
                    if (!fileCanonicalPath.startsWith(targetCanonicalPath + File.separator)) {
                        // 如果不在目标目录内，拒绝保存
                        rollbackFiles(written, backups);
                        return returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                                .setParam(UPLOADFILE_R_FILENAME, fileName)
                                .setParam(UPLOADFILE_R_ERRORMESSAGE, "Invalid file path");
                    }
                    // 覆盖已有文件前先复制备份：后续任一文件失败时恢复旧内容，不能只删新建留下半批更新
                    if (file.exists()) {
                        if (!file.isFile()) {
                            rollbackFiles(written, backups);
                            return returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                                    .setParam(UPLOADFILE_R_FILENAME, fileName)
                                    .setParam(UPLOADFILE_R_ERRORMESSAGE, "target is not a regular file");
                        }
                        File backup = new File(file.getParentFile(),
                                "." + file.getName() + ".bak." + UUID.randomUUID().toString().replace("-", ""));
                        try {
                            Files.copy(file.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING);
                        } catch (IOException be) {
                            rollbackFiles(written, backups);
                            return returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                                    .setParam(UPLOADFILE_R_FILENAME, fileName)
                                    .setParam(UPLOADFILE_R_ERRORMESSAGE, "backup failed");
                        }
                        backups.add(new File[]{file, backup});
                    } else {
                        written.add(file);
                    }
                    fileItem.write(file);
                    String key = fieldName;
                    int suffix = 1;
                    while (fileNames.containsKey(key))
                        key = fieldName + "_" + (suffix++);
                    fileNames.put(key, fileName);
                    saveFiles.put(key, saveFilename);
                    fileIdx++;
                } catch (Exception e) {
                    rollbackFiles(written, backups);
                    return returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                            .setParam(UPLOADFILE_R_FILENAME, fileName);
                }
            }
        }
        // 全部成功：删除旧文件备份
        deleteBackups(backups);
        return returnMsg.setParam(UPLOADFILE_R_FILENAMES, fileNames)
                .setParam(UPLOADFILE_R_SAVEFILES, saveFiles);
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

    /** 回滚本批次已写盘内容：删除新建文件，恢复被覆盖旧文件 */
    private static void rollbackFiles(List<File> written, List<File[]> backups) {
        if (written != null) {
            for (File f : written) {
                try {
                    if (f != null && f.exists()) f.delete();
                } catch (Exception ignored) {
                }
            }
        }
        if (backups != null) {
            for (int i = backups.size() - 1; i >= 0; i--) {
                File[] pair = backups.get(i);
                if (pair == null || pair.length < 2 || pair[1] == null)
                    continue;
                try {
                    if (pair[1].exists()) {
                        Files.move(pair[1].toPath(), pair[0].toPath(), StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (Exception ignored) {
                    try { pair[1].delete(); } catch (Exception ignored2) { }
                }
            }
        }
    }

    private static void deleteBackups(List<File[]> backups) {
        if (backups == null)
            return;
        for (File[] pair : backups) {
            if (pair != null && pair.length > 1 && pair[1] != null) {
                try { pair[1].delete(); } catch (Exception ignored) { }
            }
        }
    }

    private TLMsg upload(Object fromWho, TLMsg msg) {
        TLMsg returnMsg = parseRequest(fromWho, msg);
        if (returnMsg.getParam(UPLOADFILE_R_ERROR) != null)
            return returnMsg;
        List<FileItem> items = (List<FileItem>) returnMsg.getParam(UPLOADFILE_R_UPLOADITEMS);
        msg.setParam(UPLOADFILE_R_UPLOADITEMS, items);
        msg.setParam("_uploadTempDir", returnMsg.getParam("_uploadTempDir"));
        TLMsg sreturnMsg = saveFile(fromWho, msg);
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

    private boolean ifFileTypePermit(String[] fileTypes, String filetyp) {
        for (int i = 0; i < fileTypes.length; i++) {
            if (fileTypes[i].equals(filetyp))
                return true;
        }
        return false;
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
     * 净化文件名，移除路径分隔符等危险字符防止路径遍历攻击
     */
    private String sanitizeFileName(String name) {
        if (name == null || name.isEmpty())
            return name;
        // 移除路径分隔符
        String cleanName = name.replace('/', '_').replace('\\', '_');
        // 移除 parent 路径引用
        cleanName = cleanName.replace("..", "_");
        // 只保留文件名部分（如果有冒号分隔的 windows 盘符路径）
        int colonIdx = cleanName.lastIndexOf(':');
        if (colonIdx >= 0)
            cleanName = cleanName.substring(colonIdx + 1);
        return cleanName;
    }

}
