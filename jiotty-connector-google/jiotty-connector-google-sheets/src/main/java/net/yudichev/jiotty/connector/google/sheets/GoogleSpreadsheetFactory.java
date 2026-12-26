package net.yudichev.jiotty.connector.google.sheets;

import com.google.api.services.sheets.v4.model.Spreadsheet;

public interface GoogleSpreadsheetFactory {
    GoogleSpreadsheet create(Spreadsheet spreadsheet);
}
