package cn.tianlong.tlobject.execl;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 消息对象分析1214-2 Excel 修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：中间空单元格列对齐（getLastCellNum）、数字单元格整数不带 .0/小数不丢精度、
 * 工作簿/输出流关闭、listToExeclFile 空列表、TLExeclToDbModule 表名/字段名校验。
 */
public class TLAudit1214ExeclSelfTest {
    static int pass = 0, fail = 0;
    static final TLObjectFactory FACTORY = new TLObjectFactory("testFactory", (String) null);

    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("execl1214").toFile();
        try {
            testGapCellAndNumeric("xlsx", dir);
            testGapCellAndNumeric("xls", dir);
            testListToExeclFile(dir);
            testExeclToDbValidation();
        } finally {
            deleteRecursively(dir);
        }
        System.out.println("\n==== TLAudit1214ExeclSelfTest: passed=" + pass + ", failed=" + fail + " ====");
        if (fail > 0) System.exit(1);
    }

    static void testGapCellAndNumeric(String ext, File dir) throws Exception {
        File file = new File(dir, "gap." + ext);
        Workbook wb = "xls".equals(ext) ? new HSSFWorkbook() : new XSSFWorkbook();
        Sheet sheet = wb.createSheet("s");
        Row title = sheet.createRow(0);
        title.createCell(0).setCellValue("id");
        // 第 2 列留空（不创建 cell），第 3 列是 name
        title.createCell(2).setCellValue("name");
        Row row1 = sheet.createRow(1);
        row1.createCell(0).setCellValue(1001);       // 整数不能读成 1001.0
        row1.createCell(2).setCellValue("Alice");     // 中间空列不错位
        Row row2 = sheet.createRow(2);
        row2.createCell(0).setCellValue(12.5);        // 小数保留
        row2.createCell(2).setCellValue("Bob");
        try (FileOutputStream out = new FileOutputStream(file)) {
            wb.write(out);
        }
        wb.close();

        List<HashMap<String, Object>> rows =
                TLExeclFileUtils.parseExeclFileToList(file.getAbsolutePath(), true, null);
        check(ext + " 解析两行数据", rows != null && rows.size() == 2);
        Map<String, Object> r0 = rows != null && !rows.isEmpty() ? rows.get(0) : null;
        Map<String, Object> r1 = rows != null && rows.size() > 1 ? rows.get(1) : null;
        check(ext + " 中间空列后 name 列不错位",
                r0 != null && "Alice".equals(r0.get("name"))
                        && r1 != null && "Bob".equals(r1.get("name")));
        check(ext + " 整数单元格不读成 1001.0",
                r0 != null && "1001".equals(r0.get("id")));
        check(ext + " 小数单元格保留 12.5",
                r1 != null && "12.5".equals(r1.get("id")));

        // 解析完成后应释放文件句柄：Windows 上可删除
        deleteRecursively(dir);
        boolean deleted = !file.exists();
        // 重建目录供后续用例使用
        dir.mkdirs();
        check(ext + " 解析后关闭工作簿/输入流（文件可删除）", deleted);
    }

    static void testListToExeclFile(File dir) throws Exception {
        String path = new File(dir, "empty.xlsx").getAbsolutePath();
        String r1 = TLExeclFileUtils.listToExeclFile(new ArrayList<>(), path, null);
        check("listToExeclFile 空列表+无标题不越界返回 null", r1 == null);

        LinkedHashMap<String, String> titles = new LinkedHashMap<>();
        titles.put("id", "编号");
        titles.put("name", "姓名");
        String r2 = TLExeclFileUtils.listToExeclFile(new ArrayList<>(), path, titles);
        check("listToExeclFile 显式标题+空列表可写表头", path.equals(r2) && new File(path).isFile());

        List<Map<String, Object>> data = new ArrayList<>();
        LinkedHashMap<String, Object> row = new LinkedHashMap<>();
        row.put("id", 7);
        row.put("name", "Tom");
        data.add(row);
        String out = new File(dir, "data.xls").getAbsolutePath();
        String r3 = TLExeclFileUtils.listToExeclFile(data, out, titles);
        check("listToExeclFile 正常写出", out.equals(r3) && new File(out).isFile());
        List<HashMap<String, Object>> parsed =
                TLExeclFileUtils.parseExeclFileToList(out, true, null);
        check("写出后可读回且列值正确", parsed != null && parsed.size() == 1
                && "7".equals(parsed.get(0).get("编号"))
                && "Tom".equals(parsed.get(0).get("姓名")));
    }

    static void testExeclToDbValidation() {
        TLExeclToDbModule module = new TLExeclToDbModule("execlDbTest", FACTORY);
        List<HashMap<String, Object>> datas = new ArrayList<>();
        HashMap<String, Object> row = new HashMap<>();
        row.put("id", "1");
        datas.add(row);

        TLMsg badTable = new TLMsg().setAction("execlToDb")
                .setParam("table", "users; drop table users")
                .setParam("datas", datas);
        TLMsg r1 = module.execlToDb(null, badTable);
        check("非法表名被拒绝", r1 != null && !r1.parseBoolean("result", true)
                && String.valueOf(r1.getParam("error")).contains("非法表名"));

        TLMsg empty = new TLMsg().setAction("execlToDb").setParam("table", "users")
                .setParam("datas", new ArrayList<>());
        TLMsg r2 = module.execlToDb(null, empty);
        check("空 datas 返回失败不越界", r2 != null && !r2.parseBoolean("result", true));

        List<HashMap<String, Object>> badFields = new ArrayList<>();
        HashMap<String, Object> badRow = new HashMap<>();
        badRow.put("bad field", "x");
        badFields.add(badRow);
        TLMsg badFieldMsg = new TLMsg().setAction("execlToDb").setParam("table", "users")
                .setParam("datas", badFields);
        TLMsg r3 = module.execlToDb(null, badFieldMsg);
        check("非法字段名被拒绝", r3 != null && !r3.parseBoolean("result", true)
                && String.valueOf(r3.getParam("error")).contains("非法字段名"));
    }

    static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null)
                for (File c : children) deleteRecursively(c);
        }
        f.delete();
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
