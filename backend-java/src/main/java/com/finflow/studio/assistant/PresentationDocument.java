package com.finflow.studio.assistant;

import java.time.LocalDate;
import java.util.*;

/** Reject unusable result data before reporting a renderer step successful. */
public final class PresentationDocument {
    private PresentationDocument() {}
    public static void validate(Map<?, ?> document) {
        if ("heatmap".equals(document.get("type"))) {
            if (!(document.get("matrix") instanceof Map<?,?> m) || !(m.get("rows") instanceof List<?> rows) || !(m.get("columns") instanceof List<?> columns)
                || rows.size()>500 || columns.size()>100 || rows.size()*columns.size()>10000
                || rows.stream().anyMatch(x->!(x instanceof String)) || columns.stream().anyMatch(x->!(x instanceof String))
                || new HashSet<>(rows).size()!=rows.size() || new HashSet<>(columns).size()!=columns.size()
                || !(m.get("values") instanceof List<?> values) || values.size()!=rows.size()) throw new IllegalArgumentException("热力图维度无效或超过10000个单元格");
            for(var row:values) if(!(row instanceof List<?> cells)||cells.size()!=columns.size()||cells.stream().anyMatch(x->x!=null&&(!(x instanceof Number n)||!Double.isFinite(n.doubleValue()))))throw new IllegalArgumentException("热力图数值需与维度一致，缺失值使用null");
        }
        if ("table".equals(document.get("type"))) {
            if (!(document.get("fields") instanceof List<?> fields) || fields.size()>50 || !(document.get("rows") instanceof List<?> rows) || rows.size()>5000) throw new IllegalArgumentException("表格数据超过限制");
            for(var field:fields) if(!(field instanceof Map<?,?> f)||!(f.get("key") instanceof String)||!(f.get("label") instanceof String))throw new IllegalArgumentException("表格字段无效");
            for(var row:rows)if(!(row instanceof Map<?,?>))throw new IllegalArgumentException("表格行无效");
        }

        if ("tasks".equals(document.get("type"))) {
            if (!(document.get("tasks") instanceof List<?> tasks) || tasks.size() > 5000)
                throw new IllegalArgumentException("任务视图最多支持5000项任务");
            var parents = new LinkedHashMap<String, String>();
            for (var value : tasks) {
                if (!(value instanceof Map<?, ?> task) || !(task.get("id") instanceof String id) || id.isBlank()
                        || parents.containsKey(id) || !(task.get("title") instanceof String title) || title.isBlank())
                    throw new IllegalArgumentException("任务编号重复或任务名称为空");
                Object parent = task.get("parentId");
                if (parent != null && !(parent instanceof String)) throw new IllegalArgumentException("父任务编号必须是文本");
                parents.put(id, parent == null ? "" : (String) parent);
                for (var field : List.of("owner", "status"))
                    if (task.get(field) != null && !(task.get(field) instanceof String)) throw new IllegalArgumentException("任务字段必须是文本：" + field);
                if (task.get("progress") != null && (!(task.get("progress") instanceof Number n)
                        || !Double.isFinite(n.doubleValue()) || n.doubleValue() < 0 || n.doubleValue() > 100))
                    throw new IllegalArgumentException("任务进度必须在0到100之间");
                for (var field : List.of("start", "end")) {
                    var date = task.get(field);
                    if (date == null || "".equals(date)) continue;
                    try { if (!(date instanceof String text) || !LocalDate.parse(text).toString().equals(text)) throw new IllegalArgumentException(); }
                    catch (RuntimeException e) { throw new IllegalArgumentException("任务日期无效：" + field); }
                }
                if (task.get("start") instanceof String start && task.get("end") instanceof String end && !start.isEmpty() && !end.isEmpty() && start.compareTo(end) > 0)
                    throw new IllegalArgumentException("任务结束日期不能早于开始日期");
            }
            for (var id : parents.keySet()) {
                var seen = new HashSet<String>(); seen.add(id);
                var parent = parents.get(id);
                while (!parent.isEmpty()) {
                    if (!parents.containsKey(parent) || !seen.add(parent)) throw new IllegalArgumentException("任务层级包含不存在的父任务或循环");
                    parent = parents.get(parent);
                }
            }
        }
        if ("chart".equals(document.get("type"))) {
            if (!(document.get("chart") instanceof Map<?, ?> c) || !Set.of("bar", "line", "pie").contains(c.get("kind"))
                    || !(c.get("labels") instanceof List<?> labels) || labels.size() > 1000 || labels.stream().anyMatch(x -> !(x instanceof String))
                    || !(c.get("series") instanceof List<?> series) || series.isEmpty() || series.size() > 20)
                throw new IllegalArgumentException("图表类型、标签或系列无效");
            for (var value : series) {
                if (!(value instanceof Map<?, ?> item) || !(item.get("name") instanceof String)
                        || !(item.get("values") instanceof List<?> values) || values.size() != labels.size()
                        || values.stream().anyMatch(x -> !(x instanceof Number n) || !Double.isFinite(n.doubleValue())))
                    throw new IllegalArgumentException("图表系列必须与标签等长且包含有效数字");
            }
        }
    }
}
