package com.finflow.studio.teamops;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;

/** A wake hint can be lost or reach another replica. Re-offer the same id until
 * the worker reports a check or the request expires. Never expose the id to Web. */
record TeamDeviceCheck(boolean supported,String id,Instant requestedAt) {
    static TeamDeviceCheck read(ResultSet row) throws SQLException {
        var at=row.getTimestamp("update_check_at");
        return new TeamDeviceCheck(row.getBoolean("update_check_supported"),row.getString("update_check_id"),
                at==null?null:at.toInstant());
    }

    String pending(Instant now) {
        return supported && requestedAt!=null && requestedAt.plusSeconds(90).isAfter(now)?id:null;
    }

    String control(TeamDeviceUpdate.View status,Instant now) {
        if (!supported || status==null || status.phase().equals("MANUAL") || status.phase().equals("SETUP_REQUIRED"))
            return null;
        if (pending(now)!=null) return "PENDING";
        // Match the UI's stale bounds. A lost terminal status must not permanently disable retries.
        int minutes=switch(status.phase()) {
            case "CHECKING" -> 2;
            case "DOWNLOADING" -> 32;
            case "VERIFYING" -> 10;
            case "PREPARING" -> 20;
            case "WAITING" -> 17;
            case "INSTALLING" -> 3;
            default -> 0;
        };
        if (minutes>0 && status.reportedAt().plusSeconds(minutes*60L).isAfter(now)) return "BUSY";
        if (requestedAt!=null && requestedAt.plusSeconds(5).isAfter(now)) return "COOLDOWN";
        return id==null?"READY":"EXPIRED";
    }
}
