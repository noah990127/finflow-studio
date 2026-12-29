package com.finflow.studio.office;

import java.util.Map;

public final class OfficeModels {
    private OfficeModels() { }

    public record SessionResponse(boolean enabled, String documentServerUrl, String workingResourceId,
                                  String message, Map<String, Object> config, Integer generation) {
        public SessionResponse(boolean enabled,String documentServerUrl,String workingResourceId,
                               String message,Map<String,Object> config) {
            this(enabled,documentServerUrl,workingResourceId,message,config,null);
        }
        @Override public String toString() { return "OfficeSession[redacted]"; }
    }

    public record CallbackRequest(Integer status, String url, String key, String token) {
        @Override public String toString() { return "OfficeCallback[redacted]"; }
    }
}
