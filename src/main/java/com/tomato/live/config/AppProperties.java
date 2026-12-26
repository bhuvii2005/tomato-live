package com.tomato.live.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

@ConfigurationProperties(prefix = "app")
public class AppProperties {

    private String mode = "all";
    private Jwt jwt = new Jwt();
    private Webhook webhook = new Webhook();
    private Eval eval = new Eval();
    private Location location = new Location();
    private Dispatch dispatch = new Dispatch();
    private RateLimit rateLimit = new RateLimit();
    private Ai ai = new Ai();

    public String getMode() { return mode; }
    public void setMode(String mode) { this.mode = mode; }
    public Jwt getJwt() { return jwt; }
    public void setJwt(Jwt jwt) { this.jwt = jwt; }
    public Webhook getWebhook() { return webhook; }
    public void setWebhook(Webhook webhook) { this.webhook = webhook; }
    public Eval getEval() { return eval; }
    public void setEval(Eval eval) { this.eval = eval; }
    public Location getLocation() { return location; }
    public void setLocation(Location location) { this.location = location; }
    public Dispatch getDispatch() { return dispatch; }
    public void setDispatch(Dispatch dispatch) { this.dispatch = dispatch; }
    public RateLimit getRateLimit() { return rateLimit; }
    public void setRateLimit(RateLimit rateLimit) { this.rateLimit = rateLimit; }
    public Ai getAi() { return ai; }
    public void setAi(Ai ai) { this.ai = ai; }

    public boolean isWorkerEnabled() {
        return "all".equalsIgnoreCase(mode) || "worker".equalsIgnoreCase(mode);
    }

    public static class Jwt {
        private String secret;
        private long expirationSeconds = 86400;
        public String getSecret() { return secret; }
        public void setSecret(String secret) { this.secret = secret; }
        public long getExpirationSeconds() { return expirationSeconds; }
        public void setExpirationSeconds(long expirationSeconds) { this.expirationSeconds = expirationSeconds; }
    }

    public static class Webhook {
        private String secret = "whsec_aiopen_r2_test";
        private long toleranceSeconds = 300;
        public String getSecret() { return secret; }
        public void setSecret(String secret) { this.secret = secret; }
        public long getToleranceSeconds() { return toleranceSeconds; }
        public void setToleranceSeconds(long toleranceSeconds) { this.toleranceSeconds = toleranceSeconds; }
    }

    public static class Eval {
        private boolean enabled = true;
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
    }

    public static class Location {
        private long offlineTimeoutSeconds = 60;
        private long sweeperIntervalMs = 5000;
        public long getOfflineTimeoutSeconds() { return offlineTimeoutSeconds; }
        public void setOfflineTimeoutSeconds(long offlineTimeoutSeconds) { this.offlineTimeoutSeconds = offlineTimeoutSeconds; }
        public long getSweeperIntervalMs() { return sweeperIntervalMs; }
        public void setSweeperIntervalMs(long sweeperIntervalMs) { this.sweeperIntervalMs = sweeperIntervalMs; }
    }

    public static class Dispatch {
        private long offerTimeoutSeconds = 30;
        private long retryDelayMs = 1500;
        private List<Double> radiiKm = List.of(3.0, 5.0, 10.0, 25.0);
        private int workerThreads = 8;
        private double batchMaxPickupKm = 1.0;
        private double batchMaxDetourKm = 2.0;
        private double batchMinCosineSimilarity = 0.7;

        public long getOfferTimeoutSeconds() { return offerTimeoutSeconds; }
        public void setOfferTimeoutSeconds(long offerTimeoutSeconds) { this.offerTimeoutSeconds = offerTimeoutSeconds; }
        public long getRetryDelayMs() { return retryDelayMs; }
        public void setRetryDelayMs(long retryDelayMs) { this.retryDelayMs = retryDelayMs; }
        public List<Double> getRadiiKm() { return radiiKm; }
        public void setRadiiKm(List<Double> radiiKm) { this.radiiKm = radiiKm; }
        public int getWorkerThreads() { return workerThreads; }
        public void setWorkerThreads(int workerThreads) { this.workerThreads = workerThreads; }
        public double getBatchMaxPickupKm() { return batchMaxPickupKm; }
        public void setBatchMaxPickupKm(double batchMaxPickupKm) { this.batchMaxPickupKm = batchMaxPickupKm; }
        public double getBatchMaxDetourKm() { return batchMaxDetourKm; }
        public void setBatchMaxDetourKm(double batchMaxDetourKm) { this.batchMaxDetourKm = batchMaxDetourKm; }
        public double getBatchMinCosineSimilarity() { return batchMinCosineSimilarity; }
        public void setBatchMinCosineSimilarity(double batchMinCosineSimilarity) { this.batchMinCosineSimilarity = batchMinCosineSimilarity; }
    }

    public static class RateLimit {
        private boolean enabled = true;
        private int defaultRequestsPerMinute = 3000;
        private int locationRequestsPerMinute = 3000;
        private int supportRequestsPerMinute = 300;
        private int authRequestsPerMinute = 600;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getDefaultRequestsPerMinute() { return defaultRequestsPerMinute; }
        public void setDefaultRequestsPerMinute(int defaultRequestsPerMinute) { this.defaultRequestsPerMinute = defaultRequestsPerMinute; }
        public int getLocationRequestsPerMinute() { return locationRequestsPerMinute; }
        public void setLocationRequestsPerMinute(int locationRequestsPerMinute) { this.locationRequestsPerMinute = locationRequestsPerMinute; }
        public int getSupportRequestsPerMinute() { return supportRequestsPerMinute; }
        public void setSupportRequestsPerMinute(int supportRequestsPerMinute) { this.supportRequestsPerMinute = supportRequestsPerMinute; }
        public int getAuthRequestsPerMinute() { return authRequestsPerMinute; }
        public void setAuthRequestsPerMinute(int authRequestsPerMinute) { this.authRequestsPerMinute = authRequestsPerMinute; }
    }

    public static class Ai {
        private String geminiApiKey = "";
        private String geminiModel = "gemini-2.5-flash";

        public String getGeminiApiKey() { return geminiApiKey; }
        public void setGeminiApiKey(String geminiApiKey) { this.geminiApiKey = geminiApiKey; }
        public String getGeminiModel() { return geminiModel; }
        public void setGeminiModel(String geminiModel) { this.geminiModel = geminiModel; }
    }
}
