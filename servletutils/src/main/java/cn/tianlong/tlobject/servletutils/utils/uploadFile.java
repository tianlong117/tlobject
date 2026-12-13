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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import static cn.tianlong.tlobject.servletutils.TLParamString.*;

/**
 * 创建日期：${Date}${time}
 * 描述:
 * 作者:tianlong
 */
public class uploadFile extends TLWServModule {
    protected String fileTypes[];
    protected String filePath = "/uploads";
    protected int fileSizeMax = 0;
    /** 单次上传文件数上限（模块配置；请求参数 fileCountMax 可覆盖；<=0 不限） */
    protected int fileCountMax = 0;
    protected String charset = UTF8;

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
        if (params.get(UPLOADFILE_R_FILESIZEMAX) != null && !params.get(UPLOADFILE_R_FILESIZEMAX).isEmpty())
            fileSizeMax = Integer.parseInt(params.get(UPLOADFILE_R_FILESIZEMAX)) * 1024 * 1024;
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
        factory.setRepository(repository);// 设置工程对象的仓库
        ServletFileUpload handler = new ServletFileUpload(factory);// 实例化 servletFileupload 上传
        // 参数可能来自 XML 配置（TLWUploadInInterface 传的是 String）或 webui（int）：
        // 直接 (int) 强转对 String 会 CCE
        int upfileSizeMax = fileSizeMax;
        Object fsObj = msg.getParam(UPLOADFILE_P_FILESIZE);
        if (fsObj instanceof Number)
            upfileSizeMax = ((Number) fsObj).intValue();
        else if (fsObj != null) {
            try { upfileSizeMax = Integer.parseInt(String.valueOf(fsObj).trim()); }
            catch (NumberFormatException ignored) { }
        }
        if (upfileSizeMax > 0)
            handler.setFileSizeMax(upfileSizeMax);
        List<FileItem> items = null;
        try {
            items = handler.parseRequest(request);
        } catch (FileUploadBase.FileSizeLimitExceededException e) {
            return createMsg().setParam(UPLOADFILE_R_ERROR, true).setParam(UPLOADFILE_R_FILESIZEMAX, upfileSizeMax);
        } catch (FileUploadException e) {
            e.printStackTrace();
        }
        if (items == null)
            return createMsg().setParam(UPLOADFILE_R_ERROR, true).setParam(UPLOADFILE_R_FILENAME, null);
        TLMsg returnMsg = createMsg();
        HashMap<String, String> datas = new HashMap<>();
        for (FileItem fileItem : items) {
            if (fileItem.isFormField()) {
                String fieldName = fileItem.getFieldName();
                String value = "";
                try {
                    value = fileItem.getString(charset);
                } catch (UnsupportedEncodingException e) {
                    e.printStackTrace();
                }
                datas.put(fieldName, value);
            }
        }
        return returnMsg.setParam(UPLOADFILE_R_UPLOADITEMS, items).setParam(UPLOADFILE_R_UPLOADPARAMS, datas);
    }

    private TLMsg saveFile(Object fromWho, TLMsg msg) {
        HashMap<String, String> fileNames = new HashMap<>();
        HashMap<String, String> saveFiles = new HashMap<>();
        List<FileItem> items = (List<FileItem>) msg.getParam(UPLOADFILE_R_UPLOADITEMS);
        Object newFileName = msg.getParam(UPLOADFILE_P_NEWFILENAME);
        boolean changeName = msg.parseBoolean(UPLOADFILE_P_NOCHANGENAME, true);
        int i = 0;
        TLMsg returnMsg = createMsg();
        if (items == null) {
            return returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                    .setParam(UPLOADFILE_R_ERRORMESSAGE, "no upload items");
        }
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
        // 本次新写入的文件：后续任一文件校验/写入失败时清理，避免"磁盘有文件但业务拿不到"
        List<File> written = new ArrayList<>();

        // 获取目标目录的规范路径（用于后续验证）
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
        String realPath = ctx.getRealPath(filepath);
        if (realPath == null) {
            // Jetty 内嵌 ServletContextHandler 无 resourceBase → getRealPath 返回 null：
            // 绝对路径直接用；相对路径相对启动目录（user.dir）解析
            File fp = new File(filepath);
            realPath = fp.isAbsolute() ? fp.getPath()
                    : new File(System.getProperty("user.dir"), filepath).getPath();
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
                    fileName = "unnamed_" + System.currentTimeMillis();
                }
                String fileType = fileItem.getContentType();

                // --- 文件名生成逻辑（保持不变） ---
                if (changeName) {
                    String type = StringUtils.substringAfterLast(fileName, ".");
                    if (newFileName != null) {
                        if (newFileName instanceof String) {
                            if (fileNums == 1) {
                                fileName = newFileName + "." + type;
                            } else {
                                fileName = newFileName + "_" + i + "." + type;
                            }
                        } else if (newFileName instanceof ArrayList) {
                            fileName = ((ArrayList) newFileName).get(i) + "." + type;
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
                        // 带毫秒：同秒多文件（批量上传/重试）会互相覆盖
                        if (type != null && !type.isEmpty()) {
                            fileName = fileName + "_" + TLDateUtils.getNowDateStr("yyyyMMddHHmmssSSS") + "." + type;
                        } else {
                            fileName = fileName + "_" + TLDateUtils.getNowDateStr("yyyyMMddHHmmssSSS");
                        }
                    }
                }
                // 最终文件名只保留文件名部分（无路径）
                fileName = new File(fileName).getName(); // 再次净化，确保无路径分隔符

                // --- 文件类型检查：消息参数优先，未传时用模块配置（模块级 fileTypes 此前从未生效） ---
                String[] fileTypes = resolveFileTypes(msg);
                if (fileTypes != null && fileTypes.length > 0 && !ifFileTypePermit(fileTypes, fileType)) {
                    cleanupWritten(written);
                    return returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                            .setParam(UPLOADFILE_R_FILETYPE, fileType);
                }
                // 基于文件名后缀二次校验：任一扩展名命中危险列表即拒绝（shell.jsp.png 不能只看 png）
                if (fileName != null && isDangerousExtension(fileName)) {
                    cleanupWritten(written);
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
                        cleanupWritten(written);
                        return returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                                .setParam(UPLOADFILE_R_FILENAME, fileName)
                                .setParam(UPLOADFILE_R_ERRORMESSAGE, "Invalid file path");
                    }
                    // 写入文件：记录本次新建的文件（覆盖已有文件时不删除用户原文件）
                    if (!file.exists())
                        written.add(file);
                    fileItem.write(file);
                    fileNames.put(fieldName, fileName);
                    saveFiles.put(fieldName, saveFilename);
                    i++;
                } catch (Exception e) {
                    cleanupWritten(written);
                    return returnMsg.setParam(UPLOADFILE_R_ERROR, true)
                            .setParam(UPLOADFILE_R_FILENAME, fileName);
                } finally {
                    // 写入完成（成功/失败）后清理 FileItem 的临时文件：不能只靠 finalize，
                    // 大流量下临时文件会堆积到 GC 才释放
                    try { fileItem.delete(); } catch (Exception ignored) { }
                }
            }
        }
        return returnMsg.setParam(UPLOADFILE_R_FILENAMES, fileNames)
                .setParam(UPLOADFILE_R_SAVEFILES, saveFiles);
    }
    private TLMsg upload(Object fromWho, TLMsg msg) {
        TLMsg returnMsg = parseRequest(fromWho, msg);
        if (returnMsg.getParam(UPLOADFILE_R_ERROR) != null)
            return returnMsg;
        List<FileItem> items = (List<FileItem>) returnMsg.getParam(UPLOADFILE_R_UPLOADITEMS);
        msg.setParam(UPLOADFILE_R_UPLOADITEMS, items);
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
        "exe", "sh", "bat", "cmd", "com", "dll", "so", "js", "jsp", "php", "asp", "aspx", "war", "jar"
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

    /** 上传中途失败：删除本次新建的文件，避免磁盘残留而业务侧拿不到文件名 */
    private void cleanupWritten(List<File> written) {
        for (File f : written) {
            try {
                if (f != null && f.exists()) f.delete();
            } catch (Exception ignored) {
            }
        }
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
