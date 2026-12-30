package com.finflow.studio.assistant;

import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonToken;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonReadFeature;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/** Pure local operations. The model cannot select a class, expression, URL, file or identity. */
@Component
public class CrewToolbox {
    public record Call(String name, String result) {}

    private static final String OPEN = "<tool>";
    private static final String CLOSE = "</tool>";
    private static final Pattern NUMBER = Pattern.compile("-?(?:0|[1-9][0-9]{0,17})(?:\\.[0-9]{1,12})?");
    private static final Pattern DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");
    private final ObjectReader reader;

    public CrewToolbox(JsonMapper json) {
        var strict = json.reader().with(StreamReadFeature.STRICT_DUPLICATE_DETECTION);
        for (var feature : JsonReadFeature.values()) strict = strict.without(feature);
        this.reader = strict;
    }

    private static final Pattern ENVELOPE = Pattern.compile("\\{\\s*\"tool\"\\s*:");
    private static final Pattern SPLIT_NUMBER = Pattern.compile("[0-9.][ \\t]+[0-9.]");
    private static final String N = "(" + NUMBER.pattern() + ")";
    private static final Pattern SHARE = Pattern.compile("(?:计算|求)?" + N + "占" + N + "(?:的)?(?:百分比|比例|占比|百分之几|多少)");
    private static final Pattern DONE = Pattern.compile("(?:计算|说明)?完成(?:率|比例)[,，]已完成" + N
            + "(项|份|个|件)[,，](?:总共|总计|共)" + N + "\\2");
    private static final Pattern RANGE = Pattern.compile("(?:计算|求)?(" + DATE.pattern() + ")(?:到|至)("
            + DATE.pattern() + ")(?:之间)?(?:的)?(相隔天数|间隔天数|工作日|工作日天数)(?:并说明含义)?");

    /** Exact, self-contained requests. Never take operands from a document, partial phrase or unrelated instruction. */
    public Optional<Call> direct(String text) {
        if (SPLIT_NUMBER.matcher(text).find()) return Optional.empty();
        String value = text.strip().replaceAll("[ \\t]+", "").replaceFirst("^请(?:帮我)?", "")
                .replaceFirst("[。?？!]$", "");
        var share = SHARE.matcher(value);
        if (share.matches()) return Optional.of(arithmetic("percent",
                List.of(new BigDecimal(share.group(1)),new BigDecimal(share.group(2)))));
        var done = DONE.matcher(value);
        if (done.matches()) return Optional.of(arithmetic("percent",
                List.of(new BigDecimal(done.group(1)),new BigDecimal(done.group(3)))));
        var range = RANGE.matcher(value);
        if (!range.matches()) return Optional.empty();
        try {
            return Optional.of(calendar(range.group(3).startsWith("工作日") ? "weekdays" : "days",
                    List.of(LocalDate.parse(range.group(1)), LocalDate.parse(range.group(2)))));
        } catch (DateTimeParseException e) {
            throw invalid();
        }
    }

    // Only the daily goal selects the arithmetic hint. A pasted document, the
    // output of a previous member or the user's style preferences must not opt in.
    private static final Pattern CALCULATION=Pattern.compile(
            "计算|算出|算一?下|求和|合计|加总|总计|总额|累计|平均|相差|差额|相隔|天数|工作日|占比|百分|比例|完成率|增长率|同比|环比|分析数据|"
            + "[0-9]\\s*[+×÷*/-]\\s*[0-9]|\\b(?:calculate|sum|total|average|percent(?:age)?|ratio|difference|weekdays)\\b",
            Pattern.CASE_INSENSITIVE);

    static boolean preferProse(int index,String goal) {
        // Extract original values first. Computed values belong in subsequent steps.
        return index==0 || goal.lines()
                .filter(line->!line.startsWith("岗位　") && !line.startsWith("表达偏好　") && !line.startsWith("避免　"))
                .noneMatch(line->CALCULATION.matcher(line).find());
    }

    static String proseHint(int index) {
        return index==0 ? "只摘录原文事实和数值，保留出处、单位与待确认项。不计算。直接输出简短证据清单。"
                : "直接写出本步文字。引用原有数字，不臆造计算结果。";
    }

    public String instructions() {
        return """
                非计算任务请直接给出正文。仅在确需计算时，可单独返回 <tool> 包裹的 JSON 对象，
                op 是下列操作名之一，values 是参数数组。禁止改写输入中的操作数。
                sum 合计、average 平均数可用 1 至 64 个普通十进制数。difference 前减后、percent 前除以后转百分比，各用两个数。
                days 相隔天数、weekdays 周一到周五天数，传两个日期字符串 YYYY-MM-DD，含起日不含止日，不调休。
                """;
    }

    public Optional<Call> parse(String answer) {
        if (answer == null) return Optional.empty();
        String text = answer.strip();
        // Some providers use a single JSON envelope for the same typed request.
        boolean wrapped = ENVELOPE.matcher(text).lookingAt();
        if (!wrapped && !text.contains(OPEN) && !text.contains(CLOSE)) return Optional.empty();
        if (answer.length() > 4096) throw invalid();
        if (!wrapped) {
            if (!text.startsWith(OPEN) || !text.endsWith(CLOSE)) throw invalid();
            text = text.substring(OPEN.length(), text.length() - CLOSE.length());
        }
        var numbers = new ArrayList<BigDecimal>();
        var dates = new ArrayList<LocalDate>();
        String op = null;
        try (var p = reader.createParser(text)) {
            if (wrapped && (p.nextToken()!=JsonToken.START_OBJECT || p.nextToken()!=JsonToken.PROPERTY_NAME
                    || !"tool".equals(p.currentName()))) throw invalid();
            if (p.nextToken() != JsonToken.START_OBJECT) throw invalid();
            while (p.nextToken() == JsonToken.PROPERTY_NAME) {
                switch (p.currentName()) {
                    case "op" -> {
                        if (p.nextToken() != JsonToken.VALUE_STRING) throw invalid();
                        op = p.getString();
                    }
                    case "values" -> {
                        if (p.nextToken() != JsonToken.START_ARRAY) throw invalid();
                        while (p.nextToken() != JsonToken.END_ARRAY) {
                            if (p.currentToken() == null || numbers.size() + dates.size() >= 64) throw invalid();
                            // Validate the original lexeme before conversion. No doubles or unbounded scales.
                            if (p.currentToken().isNumeric() && NUMBER.matcher(p.getString()).matches()) {
                                numbers.add(new BigDecimal(p.getString()));
                            } else if (p.currentToken() == JsonToken.VALUE_STRING && DATE.matcher(p.getString()).matches()) {
                                dates.add(LocalDate.parse(p.getString()));
                            } else throw invalid();
                        }
                    }
                    default -> throw invalid();
                }
            }
            if (p.currentToken() != JsonToken.END_OBJECT || op == null) throw invalid();
            if (wrapped && p.nextToken() != JsonToken.END_OBJECT) throw invalid();
            if (p.nextToken() != null) throw invalid();
        } catch (JacksonException | DateTimeParseException malformed) {
            // Never include a provider or parser excerpt in an error visible to users.
            throw invalid();
        }
        if (numbers.isEmpty()) return Optional.of(calendar(op, dates));
        if (!dates.isEmpty()) throw invalid();
        return Optional.of(arithmetic(op, numbers));
    }

    private static Call arithmetic(String op, List<BigDecimal> values) {
        var sum = values.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        return switch (op) {
            case "sum" -> new Call("合计", decimal(sum));
            case "average" -> new Call("平均数", quotient(sum, BigDecimal.valueOf(values.size()), ""));
            case "difference" -> {
                if (values.size() != 2) throw invalid();
                yield new Call("差额", decimal(values.getFirst().subtract(values.getLast())));
            }
            case "percent" -> {
                if (values.size() != 2 || values.getLast().signum() == 0) throw invalid();
                yield new Call("比例百分比", quotient(values.getFirst().movePointRight(2), values.getLast(), "%"));
            }
            default -> throw invalid();
        };
    }

    private static String decimal(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    private static String quotient(BigDecimal numerator, BigDecimal denominator, String unit) {
        try {
            return decimal(numerator.divide(denominator)) + unit;
        } catch (ArithmeticException repeating) {
            return decimal(numerator.divide(denominator, 12, RoundingMode.HALF_UP)) + unit
                    + "（四舍五入至小数点后 12 位）";
        }
    }

    private static Call calendar(String op, List<LocalDate> dates) {
        if (dates.size() != 2) throw invalid();
        var from = dates.getFirst();
        long days = ChronoUnit.DAYS.between(from, dates.getLast());
        if (days < 0 || from.getYear() < 1) throw invalid();
        if ("days".equals(op)) return new Call("相隔天数", days + " 天（含起日，不含止日）");
        if (!"weekdays".equals(op)) throw invalid();
        long business = days / 7 * 5;
        for (int i = 0; i < days % 7; i++) {
            if (from.plusDays(i).getDayOfWeek().getValue() <= 5) business++;
        }
        return new Call("工作日", business + " 天（含起日，不含止日，仅周一至周五，未计节假日及调休）");
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("工具调用格式或参数有误，请核对所选运算和输入。");
    }
}
