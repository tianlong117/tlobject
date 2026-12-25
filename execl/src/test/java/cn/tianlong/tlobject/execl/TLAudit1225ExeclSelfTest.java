package cn.tianlong.tlobject.execl;

import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.FormulaEvaluator;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;

/**
 * Excel 公式单元格取值自测（runnable main，无 JUnit）。
 *
 * <p>背景（消息框架+分析 1225-2 严重项）：FORMULA 单元格原本返回 getCellFormula()
 * （"SUM(A1:A10" 这类公式文本），带公式的报表导入后数值列静默变成公式串。
 * 修复后取缓存计算结果（evaluateFormulaCell 后缓存类型/值有效）；缓存不可读才回退公式文本。</p>
 * 失败退出码 1。
 */
public class TLAudit1225ExeclSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        try (Workbook wb = new HSSFWorkbook()) {
            Sheet sheet = wb.createSheet("s");
            Row row = sheet.createRow(0);
            Cell num = row.createCell(0);
            num.setCellFormula("1+2");
            Cell str = row.createCell(1);
            str.setCellFormula("CONCATENATE(\"a\",\"b\")");
            FormulaEvaluator ev = wb.getCreationHelper().createFormulaEvaluator();
            ev.evaluateFormulaCell(num);
            ev.evaluateFormulaCell(str);

            String nv = TLExeclFileUtils.getCellValue(num);
            String sv = TLExeclFileUtils.getCellValue(str);
            check("公式（数值）取缓存计算结果 3（不是公式文本 " + nv + "）", "3".equals(nv));
            check("公式（字符串）取缓存计算结果 ab（不是公式文本 " + sv + "）", "ab".equals(sv));
        }
        System.out.println("[TLAudit1225ExeclSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
