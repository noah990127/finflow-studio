package com.finflow.studio.teamops;

import java.time.Instant;
import java.util.*;

import static com.finflow.studio.teamops.TeamWorkload.*;

/** Bounded reads for the governed assistant tool, derived from the same authorized board as the UI. */
public record TeamLoadPage(Instant asOf, Counts summary, String filter, int total, List<Row> items) {
    public record Row(String person, String account, String agent, boolean unavailable, boolean inactive,
                      long open, long pendingReview, long overdue, long due, long stale, long blocked,
                      long needsHelp, long atRisk, long ai) {
        static Row of(String name,String id,String agent,boolean unavailable,boolean inactive,Counts c) {
            return new Row(name,id,agent,unavailable,inactive,c.open,c.submitted,c.overdue,c.due,c.stale,c.blocked,
                    c.feedback,c.risk,c.ai);
        }
    }
    private static final Comparator<Row> FOCUS = Comparator.comparingLong(Row::needsHelp)
            .thenComparingLong(Row::overdue).thenComparingLong(Row::blocked).thenComparingLong(Row::stale)
            .thenComparingLong(Row::atRisk).thenComparingLong(Row::due).thenComparingLong(Row::open).reversed()
            .thenComparing(Row::account).thenComparing(Row::agent);
    static TeamLoadPage from(Board board, String filter, int page) {
        var order = switch (filter) {
            case "FOCUS","AI" -> FOCUS;
            case "MORE" -> Comparator.comparingLong(Row::open).reversed().thenComparing(FOCUS);
            case "FEWER" -> Comparator.comparingLong((Row r) -> r.open-r.pendingReview)
                    .thenComparingLong(Row::atRisk).thenComparingLong(Row::open).thenComparing(Row::account);
            default -> throw new IllegalArgumentException("请选择 FOCUS、MORE、FEWER 或 AI");
        };
        var rows = new ArrayList<Row>();
        if ("AI".equals(filter)) {
            var byId = new HashMap<String,MemberLoad>();
            board.members().forEach(m -> byId.put(m.username,m));
            for (var a : board.agents()) {
                var m = byId.get(a.username);
                if (m != null) rows.add(Row.of(m.displayName,m.username,a.name,m.unavailable,m.inactive,a));
            }
        } else {
            for (var m : board.members()) {
                if ("FEWER".equals(filter) && (m.inactive || m.unavailable)) continue;
                rows.add(Row.of(m.displayName,m.username,"",m.unavailable,m.inactive,m));
            }
        }
        return new TeamLoadPage(board.asOf(),board.summary(),filter,rows.size(),
                rows.stream().sorted(order).skip((page-1L)*8).limit(8).toList());
    }
}
