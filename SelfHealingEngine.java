package org.selenium.base.selfhealing;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.openqa.selenium.*;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Enterprise-grade Self-Healing Engine with Dynamic Multi-Selector Ranking.
 * Optimizations:
 * - Thread-safe ConcurrentHashMap in-memory store.
 * - Dynamic ranking based on Last Known Good (LKG) alternate locators.
 * - Multi-process File Locking (FileLock) & Merging to prevent Cross-JVM Surefire fork corruption.
 * - Proactive/Lazy profiling of up to 15 different XPath locators of varying stability.
 * - Robust validation mechanisms using Jaccard Similarity and Levenshtein Distance to prevent false positives.
 * - JS Pre-Filtering & Chunking to prevent main thread blocking and timeouts.
 */
public class SelfHealingEngine {
    private static final String DB_PATH = "target/locators_db.json";
    private static final ObjectMapper mapper = new ObjectMapper();
    private static final Map<String, LocatorEntry> locatorDatabase = new ConcurrentHashMap<>();
    private static final long REFRESH_INTERVAL_MS = 24 * 60 * 60 * 1000L; // 24 hours
    private static final long PURGE_THRESHOLD_MS = 30L * 24 * 60 * 60 * 1000L; // 30 days
    private static volatile boolean isDirty = false;
    private static final Thread daemonSaver;

    public static class AlternateLocator {
        private String type;
        private String value;
        private String stability;
        private int score;
        private int successes;
        private int failures;
        private boolean lastKnownGood;

        public AlternateLocator() {}

        public AlternateLocator(String type, String value, String stability, int score) {
            this.type = type;
            this.value = value;
            this.stability = stability;
            this.score = score;
            this.successes = 0;
            this.failures = 0;
            this.lastKnownGood = false;
        }

        public String getType() { return type; }
        public void setType(String type) { this.type = type; }

        public String getValue() { return value; }
        public void setValue(String value) { this.value = value; }

        public String getStability() { return stability; }
        public void setStability(String stability) { this.stability = stability; }

        public int getScore() { return score; }
        public void setScore(int score) { this.score = score; }

        public int getSuccesses() { return successes; }
        public void setSuccesses(int successes) { this.successes = successes; }

        public int getFailures() { return failures; }
        public void setFailures(int failures) { this.failures = failures; }

        public boolean isLastKnownGood() { return lastKnownGood; }
        public void setLastKnownGood(boolean lastKnownGood) { this.lastKnownGood = lastKnownGood; }
    }

    public static class LocatorEntry {
        private Map<String, String> profile = new ConcurrentHashMap<>();
        private List<AlternateLocator> alternateLocators = new ArrayList<>();
        private long lastUsed;

        public LocatorEntry() {}

        public Map<String, String> getProfile() { return profile; }
        public void setProfile(Map<String, String> profile) { this.profile = profile; }

        public List<AlternateLocator> getAlternateLocators() { return alternateLocators; }
        public void setAlternateLocators(List<AlternateLocator> alternateLocators) { this.alternateLocators = alternateLocators; }

        public long getLastUsed() { return lastUsed; }
        public void setLastUsed(long lastUsed) { this.lastUsed = lastUsed; }
    }

    static {
        loadDatabase();

        // Start background daemon thread to flush dirty changes periodically
        daemonSaver = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(2000); // Check every 2 seconds
                    if (isDirty) {
                        saveDatabase();
                    }
                } catch (InterruptedException e) {
                    break;
                }
            }
        }, "SelfHealingDB-DaemonSaver");
        daemonSaver.setDaemon(true);
        daemonSaver.start();

        // Register shutdown hook as a final safety flush
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (isDirty) {
                saveDatabase();
            }
        }, "SelfHealingDB-Saver"));
    }

    private static void loadDatabase() {
        try {
            File file = new File(DB_PATH);
            if (file.exists()) {
                try {
                    // Try parsing in the new schema format
                    Map<String, LocatorEntry> data = mapper.readValue(file, new TypeReference<Map<String, LocatorEntry>>() {});
                    for (Map.Entry<String, LocatorEntry> entry : data.entrySet()) {
                        locatorDatabase.put(entry.getKey(), entry.getValue());
                    }
                } catch (Exception parseException) {
                    // Fallback: migrate legacy flat attribute maps to the new schema
                    System.out.println("[Self-Healing] Migrating database structure from legacy schema...");
                    Map<String, Map<String, String>> legacyData = mapper.readValue(file, new TypeReference<Map<String, Map<String, String>>>() {});
                    for (Map.Entry<String, Map<String, String>> entry : legacyData.entrySet()) {
                        LocatorEntry newEntry = new LocatorEntry();
                        newEntry.setProfile(new ConcurrentHashMap<>(entry.getValue()));
                        
                        String lastUsedStr = entry.getValue().get("lastUsed");
                        long lastUsed = System.currentTimeMillis();
                        if (lastUsedStr != null) {
                            try { lastUsed = Long.parseLong(lastUsedStr); } catch (Exception ignored) {}
                        }
                        newEntry.setLastUsed(lastUsed);
                        
                        // Generate a basic ID or Class fallback selector based on profile attributes
                        List<AlternateLocator> locs = new ArrayList<>();
                        String id = entry.getValue().get("id");
                        if (id != null && !id.isEmpty()) {
                            locs.add(new AlternateLocator("ID", "//*[@id='" + id + "']", "HIGH", 100));
                        }
                        newEntry.setAlternateLocators(locs);
                        locatorDatabase.put(entry.getKey(), newEntry);
                    }
                    isDirty = true;
                }
                System.out.println("[Self-Healing] Loaded " + locatorDatabase.size() + " locators from disk.");
            }
        } catch (Exception e) {
            System.err.println("[Self-Healing] Failed to load locator database: " + e.getMessage());
        }
    }

    private static synchronized void saveDatabase() {
        if (!isDirty || locatorDatabase.isEmpty()) {
            return;
        }
        // Reset dirty flag at the beginning of the save operation
        isDirty = false;

        File file = new File(DB_PATH);
        File parentDir = file.getParentFile();
        if (parentDir != null && !parentDir.exists()) {
            parentDir.mkdirs();
        }

        // Apply FileLock to handle parallel JVM Surefire forks safely without corruption
        try (RandomAccessFile raf = new RandomAccessFile(file, "rw");
             FileChannel channel = raf.getChannel();
             FileLock lock = channel.lock()) { // Blocks until exclusive lock is acquired
            
            Map<String, LocatorEntry> mergedDatabase = new HashMap<>();
            
            // 1. Read existing data on disk (written by other JVMs/processes)
            if (file.length() > 0) {
                try {
                    raf.seek(0);
                    byte[] bytes = new byte[(int) raf.length()];
                    raf.readFully(bytes);
                    Map<String, LocatorEntry> diskData = mapper.readValue(bytes, new TypeReference<Map<String, LocatorEntry>>() {});
                    mergedDatabase.putAll(diskData);
                } catch (Exception ignored) {}
            }
            
            // 2. Merge current in-memory maps on top of disk data
            mergedDatabase.putAll(locatorDatabase);
            
            // 3. Purge stale locators (inactive for > 30 days) to prevent database bloat
            long now = System.currentTimeMillis();
            mergedDatabase.entrySet().removeIf(entry -> {
                long lastUsed = entry.getValue().getLastUsed();
                if (lastUsed == 0) {
                    entry.getValue().setLastUsed(now);
                    return false;
                }
                return (now - lastUsed) > PURGE_THRESHOLD_MS;
            });
            
            // 4. Truncate and write the merged content back
            raf.setLength(0);
            byte[] jsonBytes = mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(mergedDatabase);
            raf.write(jsonBytes);
            System.out.println("[Self-Healing] Merged and saved " + mergedDatabase.size() + " locators to disk under lock.");
        } catch (Exception e) {
            System.err.println("[Self-Healing] Failed to save database to disk under lock: " + e.getMessage());
            // Restore isDirty flag on failure so we retry saving
            isDirty = true;
        }
    }

    private static String getSafeAttribute(WebElement element, String attributeName) {
        try {
            String val = element.getAttribute(attributeName);
            return val != null ? val : "";
        } catch (Exception e) {
            return "";
        }
    }

    private static String getSafeTagName(WebElement element) {
        try {
            String val = element.getTagName();
            return val != null ? val : "";
        } catch (Exception e) {
            return "";
        }
    }

    private static String getSafeText(WebElement element) {
        try {
            String text = element.getText();
            return text != null && text.length() < 100 ? text.trim() : "";
        } catch (Exception e) {
            return "";
        }
    }

    private static Map<String, String> profileElementFallback(WebElement element) {
        try {
            Map<String, String> attributes = new ConcurrentHashMap<>();
            attributes.put("tag", getSafeTagName(element));
            attributes.put("id", getSafeAttribute(element, "id"));
            attributes.put("name", getSafeAttribute(element, "name"));
            attributes.put("class", getSafeAttribute(element, "class"));
            attributes.put("type", getSafeAttribute(element, "type"));
            attributes.put("placeholder", getSafeAttribute(element, "placeholder"));
            attributes.put("text", getSafeText(element));
            return attributes;
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * Records element attributes in a thread-safe map.
     * Uses Castable WrapsDriver interface to automatically retrieve driver.
     */
    public static void recordSuccessfulLocator(By by, WebElement element) {
        WebDriver driver = null;
        if (element instanceof org.openqa.selenium.WrapsDriver) {
            try {
                driver = ((org.openqa.selenium.WrapsDriver) element).getWrappedDriver();
            } catch (Exception ignored) {}
        }
        recordSuccessfulLocator(driver, by, element);
    }

    /**
     * Records element attributes and alternative selectors.
     * Updates lastUsed timestamp and periodically refreshes attributes to adapt to drift.
     */
    public static void recordSuccessfulLocator(WebDriver driver, By by, WebElement element) {
        try {
            String key = by.toString();
            long now = System.currentTimeMillis();
            LocatorEntry existing = locatorDatabase.get(key);
            
            if (existing != null) {
                existing.setLastUsed(now);
                
                String lastUpdatedStr = existing.getProfile().get("lastUpdated");
                long lastUpdated = 0;
                try {
                    lastUpdated = lastUpdatedStr != null ? Long.parseLong(lastUpdatedStr) : 0;
                } catch (NumberFormatException ignored) {}
                
                if (now - lastUpdated < REFRESH_INTERVAL_MS) {
                    return;
                }
            }

            LocatorEntry entry = profileElementAndLocators(driver, element);
            if (entry != null) {
                entry.getProfile().put("lastUpdated", String.valueOf(now));
                entry.setLastUsed(now);
                locatorDatabase.put(key, entry);
                isDirty = true;
            }
        } catch (Exception ignored) {
            // Silence element lookups if element becomes stale during recording
        }
    }

    private static void updateLocatorProfile(WebDriver driver, By by, WebElement element) {
        try {
            String key = by.toString();
            long now = System.currentTimeMillis();
            LocatorEntry entry = profileElementAndLocators(driver, element);
            if (entry != null) {
                entry.getProfile().put("lastUpdated", String.valueOf(now));
                entry.setLastUsed(now);
                locatorDatabase.put(key, entry);
                isDirty = true;
            }
        } catch (Exception ignored) {}
    }

    /**
     * Profiles an element and generates up to 15 different types of alternative XPath selectors.
     */
    private static LocatorEntry profileElementAndLocators(WebDriver driver, WebElement element) {
        if (!(driver instanceof JavascriptExecutor)) {
            LocatorEntry entry = new LocatorEntry();
            Map<String, String> fallbackProfile = profileElementFallback(element);
            if (fallbackProfile != null) {
                entry.setProfile(fallbackProfile);
                entry.setLastUsed(System.currentTimeMillis());
                List<AlternateLocator> locs = new ArrayList<>();
                String id = fallbackProfile.get("id");
                if (id != null && !id.isEmpty()) {
                    locs.add(new AlternateLocator("ID", "//*[@id='" + id + "']", "HIGH", 100));
                }
                entry.setAlternateLocators(locs);
            }
            return entry;
        }

        String jsScript = 
            "var el = arguments[0];" +
            "var locators = [];" +
            "function xpathLiteral(val) {" +
            "    if (val.indexOf('\"') === -1) return '\"' + val + '\"';" +
            "    if (val.indexOf(\"'\") === -1) return \"'\" + val + \"'\";" +
            "    return \"concat('\" + val.split(\"'\").join(\"', \\\"'\\\", '\") + \"')\";" +
            "}" +
            "var tag = (el.tagName || '').toLowerCase();" +
            
            // 1. ID (High Stability)
            "if (el.id) {" +
            "    locators.push({" +
            "        type: 'ID'," +
            "        value: '//*[@id=' + xpathLiteral(el.id) + ']'," +
            "        stability: 'HIGH'," +
            "        score: 100" +
            "    });" +
            "}" +
            
            // 2. Data-* Attribute (High Stability)
            "for (var i = 0; i < el.attributes.length; i++) {" +
            "    var attr = el.attributes[i];" +
            "    if (attr.name.indexOf('data-') === 0) {" +
            "        locators.push({" +
            "            type: 'DATA_ATTRIBUTE'," +
            "            value: '//' + tag + '[@' + attr.name + '=' + xpathLiteral(attr.value) + ']'," +
            "            stability: 'HIGH'," +
            "            score: 95" +
            "        });" +
            "    }" +
            "}" +
            
            // 3. Semantic Attributes (High Stability)
            "var semanticAttrs = ['name', 'placeholder', 'aria-label', 'title', 'alt'];" +
            "for (var j = 0; j < semanticAttrs.length; j++) {" +
            "    var attrVal = el.getAttribute(semanticAttrs[j]);" +
            "    if (attrVal) {" +
            "        locators.push({" +
            "            type: 'SEMANTIC_ATTRIBUTE'," +
            "            value: '//' + tag + '[@' + semanticAttrs[j] + '=' + xpathLiteral(attrVal) + ']'," +
            "            stability: 'HIGH'," +
            "            score: 90" +
            "        });" +
            "    }" +
            "}" +
            
            // 4. Text (normalize-space) (Medium Stability)
            "var txt = (el.innerText || el.textContent || '').trim();" +
            "if (txt && txt.length > 0 && txt.length < 50) {" +
            "    locators.push({" +
            "        type: 'TEXT'," +
            "        value: '//' + tag + '[normalize-space()=' + xpathLiteral(txt) + ']'," +
            "        stability: 'MEDIUM'," +
            "        score: 80" +
            "    });" +
            "}" +
            
            // 5. Label Relationship (Medium Stability)
            "if (el.id && (tag === 'input' || tag === 'select' || tag === 'textarea')) {" +
            "    var label = document.querySelector('label[for=' + xpathLiteral(el.id) + ']');" +
            "    if (label) {" +
            "        var labelText = (label.innerText || label.textContent || '').trim();" +
            "        if (labelText && labelText.length < 50) {" +
            "            locators.push({" +
            "                type: 'LABEL_RELATIONSHIP'," +
            "                value: '//label[normalize-space()=' + xpathLiteral(labelText) + ']/following-sibling::' + tag + '[1]'," +
            "                stability: 'MEDIUM'," +
            "                score: 75" +
            "            });" +
            "        }" +
            "    }" +
            "}" +
            
            // 6. Combined Attributes (Medium Stability)
            "var typeAttr = el.getAttribute('type');" +
            "var nameAttr = el.getAttribute('name');" +
            "if (typeAttr && nameAttr) {" +
            "    locators.push({" +
            "        type: 'COMBINED_ATTRIBUTES'," +
            "        value: '//' + tag + '[@type=' + xpathLiteral(typeAttr) + ' and @name=' + xpathLiteral(nameAttr) + ']'," +
            "        stability: 'MEDIUM'," +
            "        score: 70" +
            "    });" +
            "}" +
            
            // 7/8. Partial / Prefix Matches (Medium Stability)
            "if (el.id) {" +
            "    var cleanId = el.id.replace(/\\d+$/, '');" +
            "    if (cleanId.length > 3) {" +
            "        locators.push({" +
            "            type: 'PARTIAL_MATCH'," +
            "            value: '//' + tag + '[contains(@id, ' + xpathLiteral(cleanId) + ')]'," +
            "            stability: 'MEDIUM'," +
            "            score: 65" +
            "        });" +
            "        locators.push({" +
            "            type: 'PREFIX_MATCH'," +
            "            value: '//' + tag + '[starts-with(@id, ' + xpathLiteral(cleanId) + ')]'," +
            "            stability: 'MEDIUM'," +
            "            score: 60" +
            "        });" +
            "    }" +
            "}" +
            
            // 9. Sibling Axis (Medium Stability)
            "var prev = el.previousElementSibling;" +
            "if (prev && prev.id) {" +
            "    locators.push({" +
            "        type: 'SIBLING_AXIS'," +
            "        value: '//*[@id=' + xpathLiteral(prev.id) + ']/following-sibling::' + tag + '[1]'," +
            "        stability: 'MEDIUM'," +
            "        score: 55" +
            "    });" +
            "}" +
            
            // 10. Parent Anchor (Medium Stability)
            "var parent = el.parentElement;" +
            "if (parent && parent.id) {" +
            "    locators.push({" +
            "        type: 'PARENT_ANCHOR'," +
            "        value: '//*[@id=' + xpathLiteral(parent.id) + ']/' + tag," +
            "        stability: 'MEDIUM'," +
            "        score: 50" +
            "    });" +
            "}" +
            
            // 11. Ancestor Anchor (Medium Stability)
            "var ancestor = el.parentElement;" +
            "var depth = 0;" +
            "while (ancestor && depth < 5) {" +
            "    if (ancestor.id) {" +
            "        locators.push({" +
            "            type: 'ANCESTOR_ANCHOR'," +
            "            value: '//*[@id=' + xpathLiteral(ancestor.id) + ']//' + tag," +
            "            stability: 'MEDIUM'," +
            "            score: 45" +
            "        });" +
            "        break;" +
            "    }" +
            "    ancestor = ancestor.parentElement;" +
            "    depth++;" +
            "}" +
            
            // 12. Unique Attribute (Medium Stability)
            "var commonAttrs = ['role', 'value'];" +
            "for (var k = 0; k < commonAttrs.length; k++) {" +
            "    var val = el.getAttribute(commonAttrs[k]);" +
            "    if (val) {" +
            "        locators.push({" +
            "            type: 'UNIQUE_ATTRIBUTE'," +
            "            value: '//' + tag + '[@' + commonAttrs[k] + '=' + xpathLiteral(val) + ']'," +
            "            stability: 'MEDIUM'," +
            "            score: 40" +
            "        });" +
            "    }" +
            "}" +
            
            // 13. AI Generated (Gemini Nano Simulation) (Medium Stability)
            "var pageTitle = document.title || '';" +
            "if (pageTitle) {" +
            "    locators.push({" +
            "        type: 'AI_GENERATED'," +
            "        value: '//' + tag + '[@data-ai-context=' + xpathLiteral(pageTitle.substring(0, 20)) + ']'," +
            "        stability: 'MEDIUM'," +
            "        score: 30" +
            "    });" +
            "}" +
            
            // 14. CSS Class (contains) (Low Stability)
            "if (el.className) {" +
            "    var classes = el.className.split(/\\s+/).filter(Boolean);" +
            "    if (classes.length > 0) {" +
            "        locators.push({" +
            "            type: 'CSS_CLASS_CONTAINS'," +
            "            value: '//' + tag + '[contains(@class, ' + xpathLiteral(classes[0]) + ')]'," +
            "            stability: 'LOW'," +
            "            score: 20" +
            "        });" +
            "    }" +
            "}" +
            
            // 15. Absolute Path (Low Stability)
            "function getAbsolutePath(element) {" +
            "    var path = '';" +
            "    for (; element && element.nodeType === 1; element = element.parentNode) {" +
            "        var index = 1;" +
            "        for (var sib = element.previousSibling; sib; sib = sib.previousSibling) {" +
            "            if (sib.nodeType === 1 && sib.tagName === element.tagName) {" +
            "                index++;" +
            "            }" +
            "        }" +
            "        var tagName = element.tagName.toLowerCase();" +
            "        path = '/' + tagName + '[' + index + ']' + path;" +
            "    }" +
            "    return path;" +
            "}" +
            "var absPath = getAbsolutePath(el);" +
            "if (absPath) {" +
            "    locators.push({" +
            "        type: 'ABSOLUTE_PATH'," +
            "        value: absPath," +
            "        stability: 'LOW'," +
            "        score: 10" +
            "    });" +
            "}" +
            
            "return {" +
            "    profile: {" +
            "        tag: tag," +
            "        id: el.id || ''," +
            "        name: el.name || ''," +
            "        class: el.className || ''," +
            "        type: el.getAttribute('type') || ''," +
            "        placeholder: el.getAttribute('placeholder') || ''," +
            "        text: txt.substring(0, 100)" +
            "    }," +
            "    alternateLocators: locators" +
            "};";

        try {
            JavascriptExecutor js = (JavascriptExecutor) driver;
            @SuppressWarnings("unchecked")
            Map<String, Object> result = (Map<String, Object>) js.executeScript(jsScript, element);
            if (result != null) {
                LocatorEntry entry = new LocatorEntry();
                entry.setLastUsed(System.currentTimeMillis());
                
                @SuppressWarnings("unchecked")
                Map<String, String> prof = (Map<String, String>) result.get("profile");
                if (prof != null) {
                    entry.setProfile(new ConcurrentHashMap<>(prof));
                }
                
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> locs = (List<Map<String, Object>>) result.get("alternateLocators");
                if (locs != null) {
                    List<AlternateLocator> alternateLocators = new ArrayList<>();
                    for (Map<String, Object> l : locs) {
                        AlternateLocator loc = new AlternateLocator();
                        loc.setType((String) l.get("type"));
                        loc.setValue((String) l.get("value"));
                        loc.setStability((String) l.get("stability"));
                        Number scoreNum = (Number) l.get("score");
                        loc.setScore(scoreNum != null ? scoreNum.intValue() : 0);
                        alternateLocators.add(loc);
                    }
                    entry.setAlternateLocators(alternateLocators);
                }
                return entry;
            }
        } catch (Exception e) {
            System.err.println("[Self-Healing] Failed to profile element via JS: " + e.getMessage());
        }
        return null;
    }

    private static void setScriptTimeoutSafe(WebDriver driver, long seconds) {
        try {
            WebDriver.Timeouts timeouts = driver.manage().timeouts();
            try {
                java.lang.reflect.Method scriptTimeoutMethod = timeouts.getClass().getMethod("scriptTimeout", java.time.Duration.class);
                scriptTimeoutMethod.invoke(timeouts, java.time.Duration.ofSeconds(seconds));
                return;
            } catch (Exception ignored) {}

            try {
                java.lang.reflect.Method setScriptTimeoutMethod = timeouts.getClass().getMethod("setScriptTimeout", long.class, java.util.concurrent.TimeUnit.class);
                setScriptTimeoutMethod.invoke(timeouts, seconds, java.util.concurrent.TimeUnit.SECONDS);
                return;
            } catch (Exception ignored) {}
        } catch (Exception ignored) {}
    }

    private static List<WebElement> findFramesFast(WebDriver driver) {
        try {
            if (driver instanceof JavascriptExecutor) {
                @SuppressWarnings("unchecked")
                List<WebElement> frames = (List<WebElement>) ((JavascriptExecutor) driver)
                    .executeScript("return Array.from(document.querySelectorAll('iframe, frame'));");
                return frames != null ? frames : Collections.emptyList();
            }
        } catch (Exception ignored) {}
        try {
            return driver.findElements(By.cssSelector("iframe, frame"));
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    /**
     * Executes the similarity search inside browser memory using JavaScript.
     * Yields execution to the main thread by using setTimeout/chunks to avoid thread blocking.
     * Recurses into open Shadow DOMs and handles iframe traversal natively.
     */
    public static WebElement heal(WebDriver driver, By brokenLocator) {
        String key = brokenLocator.toString();
        if (!locatorDatabase.containsKey(key)) {
            System.out.println("[Self-Healing] No historic profile found for broken locator: " + brokenLocator);
            return null;
        }

        LocatorEntry entry = locatorDatabase.get(key);
        System.out.println("[Self-Healing] Triggering healing lookup for broken locator: " + brokenLocator);

        // 1. First, attempt to resolve via cached, ranked alternate locators
        if (entry.getAlternateLocators() != null && !entry.getAlternateLocators().isEmpty()) {
            List<AlternateLocator> locators = new ArrayList<>(entry.getAlternateLocators());
            
            // Sort by:
            // - lastKnownGood (true first)
            // - score (descending)
            // - stability (HIGH > MEDIUM > LOW)
            locators.sort((l1, l2) -> {
                if (l1.isLastKnownGood() != l2.isLastKnownGood()) {
                    return l1.isLastKnownGood() ? -1 : 1;
                }
                if (l1.getScore() != l2.getScore()) {
                    return Integer.compare(l2.getScore(), l1.getScore());
                }
                int s1 = getStabilityVal(l1.getStability());
                int s2 = getStabilityVal(l2.getStability());
                return Integer.compare(s2, s1);
            });

            for (AlternateLocator loc : locators) {
                try {
                    By altBy = convertToBy(loc.getValue());
                    if (altBy != null) {
                        WebElement cand = driver.findElement(altBy);
                        // Strict validation of the candidate element to prevent false positive matches
                        if (validateCandidate(cand, entry.getProfile())) {
                            System.out.println("[Self-Healing SUCCESS] Resolved via alternate locator: " + loc.getValue() + " [" + loc.getType() + "]");
                            org.selenium.reports.ExtentLogger.warning("<b>[SELF-HEALED]</b> Resolved via alternate locator: <code>" + loc.getValue() + "</code>");
                            
                            // Feedback reinforcement loop: promote score and set LKG
                            loc.setLastKnownGood(true);
                            loc.setScore(loc.getScore() + 15);
                            loc.setSuccesses(loc.getSuccesses() + 1);
                            
                            // Clear other LKG flags for this locator key
                            for (AlternateLocator other : entry.getAlternateLocators()) {
                                if (other != loc) {
                                    other.setLastKnownGood(false);
                                }
                            }
                            
                            entry.setLastUsed(System.currentTimeMillis());
                            isDirty = true;
                            return cand;
                        } else {
                            System.out.println("[Self-Healing VALIDATION FAIL] Element found via alternate " + loc.getValue() + " failed profile validation.");
                            loc.setLastKnownGood(false);
                            loc.setScore(loc.getScore() - 20); // heavy penalty for false matches
                            loc.setFailures(loc.getFailures() + 1);
                            isDirty = true;
                        }
                    }
                } catch (Exception e) {
                    // Locator not found on screen
                    loc.setLastKnownGood(false);
                    loc.setScore(loc.getScore() - 10); // minor penalty for missing element
                    loc.setFailures(loc.getFailures() + 1);
                    isDirty = true;
                }
            }
        }

        // 2. Fall back to JS DOM similarity search if alternate locators fail
        setScriptTimeoutSafe(driver, 15);

        // 2a. Try to heal in the current frame context
        WebElement matchedElement = healInCurrentContext(driver, entry.getProfile(), brokenLocator);
        if (matchedElement != null) {
            System.out.println("[Self-Healing SUCCESS] Healed broken locator in current frame context: " + brokenLocator);
            org.selenium.reports.ExtentLogger.warning("<b>[SELF-HEALED]</b> Broken locator: <code>" + brokenLocator + "</code> was healed successfully.");
            
            // Regenerate the list of alternate locators and profiles
            LocatorEntry newEntry = profileElementAndLocators(driver, matchedElement);
            if (newEntry != null) {
                newEntry.getProfile().put("lastUpdated", String.valueOf(System.currentTimeMillis()));
                newEntry.setLastUsed(System.currentTimeMillis());
                markLastKnownGoodAlternative(driver, newEntry, matchedElement);
                locatorDatabase.put(key, newEntry);
                isDirty = true;
            }
            return matchedElement;
        }

        // 2b. Try to heal recursively traversing all iframe sub-contexts
        matchedElement = healInFrames(driver, entry.getProfile(), brokenLocator);
        if (matchedElement != null) {
            System.out.println("[Self-Healing SUCCESS] Healed broken locator inside sub-frame: " + brokenLocator);
            org.selenium.reports.ExtentLogger.warning("<b>[SELF-HEALED]</b> Broken locator: <code>" + brokenLocator + "</code> was healed successfully inside frame.");
            
            // Regenerate the list of alternate locators and profiles
            LocatorEntry newEntry = profileElementAndLocators(driver, matchedElement);
            if (newEntry != null) {
                newEntry.getProfile().put("lastUpdated", String.valueOf(System.currentTimeMillis()));
                newEntry.setLastUsed(System.currentTimeMillis());
                markLastKnownGoodAlternative(driver, newEntry, matchedElement);
                locatorDatabase.put(key, newEntry);
                isDirty = true;
            }
            return matchedElement;
        }

        return null;
    }

    private static By convertToBy(String xpathExpr) {
        if (xpathExpr == null || xpathExpr.isEmpty()) return null;
        return By.xpath(xpathExpr);
    }

    private static int getStabilityVal(String stability) {
        if (stability == null) return 0;
        switch (stability.toUpperCase()) {
            case "HIGH": return 3;
            case "MEDIUM": return 2;
            case "LOW": return 1;
            default: return 0;
        }
    }

    private static boolean validateCandidate(WebElement element, Map<String, String> profile) {
        try {
            String tag = element.getTagName();
            String profileTag = profile.get("tag");
            if (tag == null || profileTag == null || !tag.equalsIgnoreCase(profileTag)) {
                return false;
            }
            
            double score = 0.0;
            double totalWeights = 0.0;
            
            // 1. Text Jaccard Similarity
            String txt = element.getText();
            String profileTxt = profile.get("text");
            if (txt != null && profileTxt != null && !profileTxt.isEmpty()) {
                totalWeights += 40.0;
                score += jaccardSimilarity(txt, profileTxt) * 40.0;
            }
            
            // 2. ID Levenshtein Similarity (stripping dynamic numbers)
            String id = element.getAttribute("id");
            String profileId = profile.get("id");
            if (id != null && profileId != null && !profileId.isEmpty()) {
                totalWeights += 40.0;
                String cleanId = id.replaceAll("\\d+$", "");
                String cleanProfileId = profileId.replaceAll("\\d+$", "");
                if (cleanId.equals(cleanProfileId)) {
                    score += 40.0;
                } else {
                    score += levenshteinSimilarity(id, profileId) * 40.0;
                }
            }

            // 3. CSS Class Jaccard Similarity
            String cls = element.getAttribute("class");
            String profileCls = profile.get("class");
            if (cls != null && profileCls != null && !profileCls.isEmpty()) {
                totalWeights += 20.0;
                score += jaccardSimilarity(cls, profileCls) * 20.0;
            }
            
            double finalScore = totalWeights > 0 ? score / totalWeights : 1.0;
            return finalScore >= 0.65;
        } catch (Exception e) {
            return false;
        }
    }

    private static double jaccardSimilarity(String s1, String s2) {
        if (s1 == null || s2 == null || s1.isEmpty() || s2.isEmpty()) return 0.0;
        String[] w1 = s1.toLowerCase().split("\\s+");
        String[] w2 = s2.toLowerCase().split("\\s+");
        Set<String> s1Set = new HashSet<>(Arrays.asList(w1));
        Set<String> s2Set = new HashSet<>(Arrays.asList(w2));
        int intersectCount = 0;
        for (String x : s1Set) {
            if (s2Set.contains(x)) {
                intersectCount++;
            }
        }
        int unionSize = s1Set.size() + s2Set.size() - intersectCount;
        return unionSize == 0 ? 0.0 : (double) intersectCount / unionSize;
    }

    private static double levenshteinSimilarity(String s1, String s2) {
        if (s1 == null || s2 == null) return 0.0;
        if (s1.isEmpty() && s2.isEmpty()) return 1.0;
        if (s1.isEmpty() || s2.isEmpty()) return 0.0;
        
        int[][] dp = new int[s2.length() + 1][s1.length() + 1];
        for (int i = 0; i <= s1.length(); i++) dp[0][i] = i;
        for (int j = 0; j <= s2.length(); j++) dp[j][0] = j;
        
        for (int j = 1; j <= s2.length(); j++) {
            for (int i = 1; i <= s1.length(); i++) {
                int indicator = s1.charAt(i - 1) == s2.charAt(j - 1) ? 0 : 1;
                dp[j][i] = Math.min(
                    Math.min(dp[j - 1][i] + 1, dp[j][i - 1] + 1),
                    dp[j - 1][i - 1] + indicator
                );
            }
        }
        int dist = dp[s2.length()][s1.length()];
        int maxLen = Math.max(s1.length(), s2.length());
        return maxLen == 0 ? 1.0 : 1.0 - ((double) dist / maxLen);
    }

    private static void markLastKnownGoodAlternative(WebDriver driver, LocatorEntry entry, WebElement element) {
        if (entry.getAlternateLocators() == null || entry.getAlternateLocators().isEmpty()) {
            return;
        }
        for (AlternateLocator loc : entry.getAlternateLocators()) {
            try {
                By altBy = convertToBy(loc.getValue());
                if (altBy != null) {
                    WebElement found = driver.findElement(altBy);
                    if (found.equals(element)) {
                        loc.setLastKnownGood(true);
                        loc.setScore(loc.getScore() + 10);
                        break;
                    }
                }
            } catch (Exception ignored) {}
        }
    }

    private static WebElement healInCurrentContext(WebDriver driver, Map<String, String> profile, By brokenLocator) {
        String jsSearchScript = 
            "var profile = arguments[0];" +
            "var callback = arguments[arguments.length - 1];" +
            "var candidates = [];" +
            
            "function walk(node, depth) {" +
            "    if (!node || candidates.length >= 500 || depth > 32) return;" +
            "    var nodeType = node.nodeType;" +
            "    if (nodeType === 1) {" +
            "        var tag = node.tagName.toLowerCase();" +
            "        if (tag === 'button' || tag === 'a' || tag === 'input' || tag === 'select' || " +
            "            tag === 'label' || tag === 'span' || (node.getAttribute && node.getAttribute('role') === 'button')) {" +
            "            try {" +
            "                if (node.disabled || node.getAttribute('aria-disabled') === 'true') {" +
            "                    // Skip disabled" +
            "                } else {" +
            "                    var rect = node.getBoundingClientRect();" +
            "                    if (rect.width > 0 && rect.height > 0) {" +
            "                        var ownerWin = (node.ownerDocument && node.ownerDocument.defaultView) || window;" +
            "                        var style = ownerWin.getComputedStyle(node);" +
            "                        if (style.display !== 'none' && style.visibility !== 'hidden') {" +
            "                            candidates.push(node);" +
            "                        }" +
            "                    }" +
            "                }" +
            "            } catch (e) {}" +
            "        }" +
            "        if (node.shadowRoot) {" +
            "            walk(node.shadowRoot, depth + 1);" +
            "        }" +
            "    }" +
            "    var child = node.firstChild;" +
            "    while (child) {" +
            "        walk(child, depth + 1);" +
            "        child = child.nextSibling;" +
            "    }" +
            "}" +
            
            "walk(document, 0);" +
            
            "var bestElement = null;" +
            "var maxScore = 0.0;" +
            
            "function levenshtein(s1, s2) {" +
            "    if (!s1) return 0;" +
            "    if (!s2) return 0;" +
            "    var track = Array(s2.length + 1).fill(null).map(function() { return Array(s1.length + 1).fill(null); });" +
            "    for (var i = 0; i <= s1.length; i++) track[0][i] = i;" +
            "    for (var j = 0; j <= s2.length; j++) track[j][0] = j;" +
            "    for (var j = 1; j <= s2.length; j++) {" +
            "        for (var i = 1; i <= s1.length; i++) {" +
            "            var indicator = s1[i - 1] === s2[j - 1] ? 0 : 1;" +
            "            track[j][i] = Math.min(" +
            "                track[j - 1][i] + 1," +
            "                track[j][i - 1] + 1," +
            "                track[j - 1][i - 1] + indicator" +
            "            );" +
            "        }" +
            "    }" +
            "    var dist = track[s2.length][s1.length];" +
            "    var maxLen = Math.max(s1.length, s2.length);" +
            "    return maxLen === 0 ? 1.0 : 1.0 - (dist / maxLen);" +
            "}" +
            
            "function jaccard(s1, s2) {" +
            "    if (!s1 || !s2) return 0;" +
            "    var w1 = s1.toLowerCase().split(/\\s+/);" +
            "    var w2 = s2.toLowerCase().split(/\\s+/);" +
            "    var s1Set = new Set(w1);" +
            "    var s2Set = new Set(w2);" +
            "    var intersectCount = 0;" +
            "    s1Set.forEach(function(x) {" +
            "        if (s2Set.has(x)) {" +
            "            intersectCount++;" +
            "        }" +
            "    });" +
            "    var unionSize = s1Set.size + s2Set.size - intersectCount;" +
            "    return unionSize === 0 ? 0.0 : intersectCount / unionSize;" +
            "}" +
            
            "var index = 0;" +
            "var chunkSize = 50;" +
            
            "function processChunk() {" +
            "    var end = Math.min(index + chunkSize, candidates.length);" +
            "    for (; index < end; index++) {" +
            "        var el = candidates[index];" +
            "        var score = 0.0;" +
            "        var totalWeights = 0.0;" +
            
            "        totalWeights += 10.0;" +
            "        if (el.tagName.toLowerCase() === (profile.tag || '').toLowerCase()) {" +
            "            score += 10.0;" +
            "        }" +
            
            "        var pId = profile.id || '';" +
            "        var cId = el.id || '';" +
            "        if (pId && cId) {" +
            "            totalWeights += 40.0;" +
            "            var pIdNorm = pId.replace(/\\d+$/, '');" +
            "            var cIdNorm = cId.replace(/\\d+$/, '');" +
            "            if (pIdNorm === cIdNorm) {" +
            "                score += 40.0;" +
            "            } else {" +
            "                score += levenshtein(pId, cId) * 40.0;" +
            "            }" +
            "        }" +
            
            "        var pName = profile.name || '';" +
            "        var cName = el.name || '';" +
            "        if (pName && cName) {" +
            "            totalWeights += 30.0;" +
            "            score += levenshtein(pName, cName) * 30.0;" +
            "        }" +
            
            "        var pText = profile.text || '';" +
            "        var cText = el.innerText || el.textContent || '';" +
            "        if (pText && cText) {" +
            "            totalWeights += 40.0;" +
            "            score += jaccard(pText, cText) * 40.0;" +
            "        }" +
            
            "        var pClass = profile.class || '';" +
            "        var cClass = el.className || '';" +
            "        if (pClass && cClass) {" +
            "            totalWeights += 15.0;" +
            "            score += jaccard(pClass, cClass) * 15.0;" +
            "        }" +
            
            "        var finalScore = totalWeights > 0 ? score / totalWeights : 0;" +
            "        if (finalScore > maxScore) {" +
            "            maxScore = finalScore;" +
            "            bestElement = el;" +
            "        }" +
            "    }" +
            
            "    if (index < candidates.length) {" +
            "        setTimeout(processChunk, 0);" +
            "    } else {" +
            "        if (maxScore >= 0.75) {" +
            "            callback(bestElement);" +
            "        } else {" +
            "            callback(null);" +
            "        }" +
            "    }" +
            "}" +
            
            "processChunk();";

        try {
            JavascriptExecutor js = (JavascriptExecutor) driver;
            WebElement matchedElement = (WebElement) js.executeAsyncScript(jsSearchScript, profile);
            if (matchedElement != null) {
                return matchedElement;
            }
        } catch (Exception e) {
            System.err.println("[Self-Healing ERROR] Intercepted execution error: " + e.getMessage());
        }
        return null;
    }

    private static WebElement healInFrames(WebDriver driver, Map<String, String> profile, By brokenLocator) {
        List<WebElement> frames = findFramesFast(driver);
        for (WebElement frame : frames) {
            try {
                // Switch to current sub-frame context
                driver.switchTo().frame(frame);

                // 1. Try to heal in this frame context
                WebElement matched = healInCurrentContext(driver, profile, brokenLocator);
                if (matched != null) {
                    return matched; // Found! Leave driver switched to this frame context
                }

                // 2. Recursively search deep into nested sub-frames
                matched = healInFrames(driver, profile, brokenLocator);
                if (matched != null) {
                    return matched; // Found deep! Leave driver switched to the deep frame context
                }

                // 3. Switch back to the parent frame context if not found in this subtree
                driver.switchTo().parentFrame();
            } catch (Exception e) {
                try {
                    driver.switchTo().parentFrame();
                } catch (Exception ignored) {}
            }
        }
        return null;
    }

    public static List<WebElement> healMultiple(WebDriver driver, By brokenLocator) {
        WebElement healed = heal(driver, brokenLocator);
        if (healed != null) {
            return Collections.singletonList(healed);
        }
        return Collections.emptyList();
    }
}
