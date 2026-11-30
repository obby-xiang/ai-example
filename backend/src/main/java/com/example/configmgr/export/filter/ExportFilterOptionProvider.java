package com.example.configmgr.export.filter;

import java.util.List;
import java.util.Map;

@FunctionalInterface
public interface ExportFilterOptionProvider {

    List<Map<String, String>> options();

}
