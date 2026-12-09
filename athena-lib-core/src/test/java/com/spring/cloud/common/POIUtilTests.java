package com.spring.cloud.common;

import com.spring.cloud.common.util.POIUtil;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class POIUtilTests {

    @Test
    @DisplayName("按工具方法生成的工作簿可写入字符串单元格")
    void createWorkbookAndStringCell() {
        try (Workbook workbook = POIUtil.createWorkbook()) {
            Sheet sheet = POIUtil.createSheet(workbook, "示例/无效字符:测试");
            assertNotNull(sheet);

            Row row = sheet.createRow(0);
            CellStyle cellStyle = POIUtil.createCellStyle(workbook);
            POIUtil.createStringCell(workbook, row, 0, "sample", cellStyle);

            Cell cell = row.getCell(0);
            assertNotNull(cell);
            assertEquals("sample", cell.getStringCellValue());
            assertEquals(0, cell.getColumnIndex());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
