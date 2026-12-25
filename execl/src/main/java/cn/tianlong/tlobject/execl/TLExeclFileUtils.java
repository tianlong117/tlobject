package cn.tianlong.tlobject.execl;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.db.TLDBUtils;
import cn.tianlong.tlobject.utils.TLDateUtils;
import org.apache.poi.hssf.usermodel.*;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.*;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.*;

import static cn.tianlong.tlobject.base.TLParamString.*;

/**
 * 创建日期：2020/9/59:39
 * 描述:
 * 作者:tianlong
 */
public class TLExeclFileUtils {

    public static List<HashMap<String,Object>> parseExeclFileToList(String path,Boolean hasTitle,List<String> importTitles){
        if (path == null || path.length() <= 3) {
            System.out.println("非法的文件路径!");
            return null;
        }
        int dot = path.lastIndexOf('.');
        if (dot < 0) {
            System.out.println("非法的文件路径!");
            return null;
        }
        String suffix = path.substring(dot).toLowerCase(Locale.ROOT);
        File file = new File(path);
        if (!file.exists() || !file.isFile()) {
            System.out.println("未找到指定的文件！");
            return null;
        }
        try (InputStream input = new FileInputStream(file)) {
            Workbook workBook;
            try {
                if (".xls".equals(suffix))
                    workBook = new HSSFWorkbook(input);
                else if (".xlsx".equals(suffix))
                    workBook = new XSSFWorkbook(input);
                else {
                    System.out.println("非法的文件路径!");
                    return null;
                }
            } catch (IOException e) {
                e.printStackTrace();
                return null;
            }
            // 工作簿必须显式关闭：xlsx 会持有 zip/文件句柄
            try {
                if (workBook.getNumberOfSheets() == 0)
                    return null;
                Sheet sheet = workBook.getSheetAt(0);
                return parseCell(sheet, Boolean.TRUE.equals(hasTitle), importTitles);
            } finally {
                try { workBook.close(); } catch (IOException ignored) { }
            }
        } catch (IOException e) {
            e.printStackTrace();
            return null;
        }
    }

    /**
     * @deprecated 返回的 Sheet 属于未关闭的 Workbook，调用方必须自行
     * {@code sheet.getWorkbook().close()}；内部读取请用 {@link #parseExeclFileToList}。
     */
    @Deprecated
    public static Sheet parseSheet(String path) {
        if (path == null || path.length() <= 3) {
            System.out.println("非法的文件路径!");
            return null;
        }
        int dot = path.lastIndexOf('.');
        if (dot < 0) {
            System.out.println("非法的文件路径!");
            return null;
        }
        String suffix = path.substring(dot).toLowerCase(Locale.ROOT);
        File file = new File(path);
        if (!file.exists() || !file.isFile()) {
            System.out.println("未找到指定的文件！");
            return null;
        }
        try (InputStream input = new FileInputStream(file)) {
            Workbook workBook;
            if (".xls".equals(suffix))
                workBook = new HSSFWorkbook(input);
            else if (".xlsx".equals(suffix))
                workBook = new XSSFWorkbook(input);
            else {
                System.out.println("非法的文件路径!");
                return null;
            }
            return workBook.getNumberOfSheets() == 0 ? null : workBook.getSheetAt(0);
        } catch (IOException e) {
            e.printStackTrace();
            return null;
        }
    }

    // 获取Excel内容
    public static List<HashMap<String,Object>> parseCell(Sheet sheet ,boolean hasTitle,List<String> importTitles) {
        List<HashMap<String,Object>> list = new ArrayList<>();
        if (sheet == null)
            return list;
        // Excel数据总行数
        int rowCount = sheet.getPhysicalNumberOfRows();
        if(rowCount ==0)
            return null ;
        //获取标题
        int firstRowNum =sheet.getFirstRowNum() ;
        int dataRow  ;
        List<String> titles = null;
        if( hasTitle ==true)
        {
            Row titleRow = sheet.getRow(firstRowNum);
            titles = parseTitle(titleRow);
            dataRow =firstRowNum +1 ;
        }
        else
            dataRow =firstRowNum ;
        int lastRow =sheet.getLastRowNum() ;
        // 遍历数据行，略过标题行，从第二行开始
        for (int i = dataRow; i <= lastRow; i++) {
            HashMap<String,Object> rowMap = new HashMap<>();
            Row row = sheet.getRow(i);
            if(row ==null)
                continue;
            // 必须按最后列索引遍历（getPhysicalNumberOfCells 遇到中间空单元格会提前截断/错位）
            int cellCount = row.getLastCellNum();
            if (cellCount < 0)
                cellCount = 0;
            // 遍历行单元格
            for (int j = 0; j < cellCount; j++) {
                Cell cell = row.getCell(j);
                String value =getCellValue(cell) ;
                if(titles !=null )
                {
                   if (j >= titles.size())
                       continue;
                   String title =titles.get(j) ;
                   if(title !=null && !title.isEmpty())
                   {
                       if(importTitles ==null || importTitles.isEmpty())
                          rowMap.put(title,value) ;
                       else {
                           if(importTitles.contains(title))
                               rowMap.put(title,value) ;
                       }
                   }
                }
                else
                    rowMap.put(String.valueOf(j),value) ;
            }
            list.add(rowMap);
        }
        return list;
    }
    public static List<String> parseTitle(Sheet sheet) {
        if (sheet == null)
            return new ArrayList<>();
        int firstRowNum =sheet.getFirstRowNum() ;
        Row titleRow = sheet.getRow(firstRowNum);
        return parseTitle(titleRow) ;
    }
    public static List<String> parseTitle(Row row) {
            List<String> list =new ArrayList<>() ;
            if (row == null)
                return list;
            int cellCount = row.getLastCellNum();
            if (cellCount < 0)
                cellCount = 0;
            // 遍历行单元格（按最后列索引保留中间空列，保证列号与标题对齐）
            for (int j = 0; j < cellCount; j++) {
                Cell cell = row.getCell(j);
                String value =getCellValue(cell) ;
                list.add(value) ;
            }
        return list;
    }
    //获取Cell内容
    public static String getCellValue(Cell cell) {
        String value = "";
        if(cell != null) {
            //以下是判断数据的类型
            switch (cell.getCellType()) {
                case NUMERIC://数字
                    value = numericCellText(cell);
                    break;
                case STRING: //字符串
                    value = cell.getStringCellValue();
                    break;
                case BOOLEAN: //boolean
                    value = String.valueOf(cell.getBooleanCellValue()) ;
                    break;
                case FORMULA: //公式
                    // 公式单元格要取缓存的计算结果（打开/计算过的文件才有）：
                    // 旧实现 getCellFormula() 返回 "SUM(A1:A10" 这类公式文本 → 导入后数值列变公式串
                    value = formulaCachedText(cell);
                    break;
                case BLANK: //空值
                    value = "";
                    break;
                case ERROR: //故障
                    value = "非法字符";
                    break;
                default:
                    value = "未知类型";
                    break;
            }
        }
        return value.trim();
    }

    /** NUMERIC 单元格文本：日期按格式转字符串，整数不带 .0，小数保留原值 */
    private static String numericCellText(Cell cell) {
        String value;
        if(DateUtil.isCellDateFormatted(cell)) {     // POI 5.0 起 HSSFDateUtil 已删除
            Date date = cell.getDateCellValue();
            if(date != null) {
                value = TLDateUtils.dateToStr(date,null);
            }else {
                value = "";
            }
        }else {
            double d = cell.getNumericCellValue();
            // 整数不带 .0；小数保留原值（不能直接用 DecimalFormat("0") 会四舍五入）
            if (!Double.isNaN(d) && !Double.isInfinite(d) && d == Math.rint(d)
                    && d >= Long.MIN_VALUE && d <= Long.MAX_VALUE)
                value = Long.toString((long) d);
            else
                value = BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
        }
        return value;
    }

    /** FORMULA 单元格：优先取缓存的计算结果（按缓存结果类型解码）；无缓存才回退公式文本 */
    private static String formulaCachedText(Cell cell) {
        try {
            CellType cached = cell.getCachedFormulaResultType();
            if (cached == CellType.NUMERIC)
                return numericCellText(cell);
            if (cached == CellType.STRING)
                return cell.getStringCellValue();
            if (cached == CellType.BOOLEAN)
                return String.valueOf(cell.getBooleanCellValue());
            if (cached == CellType.ERROR)
                return "非法字符";
        } catch (Exception ignored) {
            // 缓存结果不可读（旧文件/驱动差异）时回退公式文本
        }
        return cell.getCellFormula();
    }

    /**
     * @功能：手工构建一个简单格式的Excel
     */

    public static  String listToExeclFile(List<Map<String,Object>> list, String saveFile,LinkedHashMap<String,String> execlTitles) {
        // 显式给表头时允许空数据（只写表头）；未给表头需要首行推导列名
        if (execlTitles == null && (list == null || list.isEmpty()))
            return null;
        if (list == null)
            list = Collections.emptyList();
        try (HSSFWorkbook wb = new HSSFWorkbook()) {
            // 第二步，在webbook中添加一个sheet,对应Excel文件中的sheet
            HSSFSheet sheet = wb.createSheet("sheet1");
            // 第三步，在sheet中添加表头第0行,注意老版本poi对Excel的行数列数有限制short
            HSSFRow row = sheet.createRow((int) 0);
            // 第四步，创建单元格，并设置值表头 设置表头居中
            HSSFCellStyle style = wb.createCellStyle();
            style.setAlignment(HorizontalAlignment.CENTER); // 创建一个居中格式

            if(execlTitles ==null)
            {
                LinkedHashMap<String,String> titles =new LinkedHashMap<>() ;
                Map<String, Object> dataMap0= list.get(0);
                Set keySets =dataMap0.keySet() ;
                String[] keys = (String[]) keySets.toArray(new String[0]);
                for(int i=0 ; i < keys.length ; i++){
                    titles.put(keys[i],keys[i]);
                }
                execlTitles = titles;
            }
            int i=0 ;
            for(String key : execlTitles.keySet()){
                String value = execlTitles.get(key);
                HSSFCell cell = row.createCell((short) i);
                cell.setCellValue(value);
                cell.setCellStyle(style);
                i++;
            }
            // 第五步，写入实体数据 实际应用中这些数据从数据库得到，
            for (int j = 0; j < list.size();j++)
            {
                row = sheet.createRow((int) j + 1);
                Map<String,Object> execlData = list.get(j);
                // 第四步，创建单元格，并设置值
                i=0 ;
                for(String key : execlTitles.keySet())
                {
                    Object value = execlData.get(key);
                    if(value ==null)
                    {
                        row.createCell((short) i);
                        i++;
                        continue;
                    }
                    if( value instanceof  Boolean)
                       row.createCell((short) i).setCellValue((Boolean) value);
                    else if( value instanceof  String)
                        row.createCell((short) i).setCellValue((String) value);
                    else if( value instanceof  Integer)
                        row.createCell((short) i).setCellValue((int) value);
                    else if( value instanceof  Long)
                        row.createCell((short) i).setCellValue((Long) value);
                    else if( value instanceof  Double)
                        row.createCell((short) i).setCellValue((Double) value);
                    else if( value instanceof  BigDecimal)
                        row.createCell((short) i).setCellValue(((BigDecimal) value).doubleValue());
                    else if( value instanceof BigInteger)
                        row.createCell((short) i).setCellValue(((BigInteger) value).longValue());
                    else
                        row.createCell((short) i).setCellValue(value.toString());
                    i++;
                }
           }
            // 第六步，将文件存到指定位置（输出流 try-with-resources，写失败也关闭）
            try (FileOutputStream fout = new FileOutputStream(saveFile)) {
                wb.write(fout);
            }
            return  saveFile ;
        } catch (Exception e) {
            e.printStackTrace();
            return null ;
        }
    }


}
