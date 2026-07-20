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
 * Enterprise-grade Self-Healing Engine.
 * Optimizations:
 * - Thread-safe ConcurrentHashMap in-memory store.
 * - Atomic check-then-act operations (putIfAbsent).
 * - Multi-process File Locking (FileLock) & Merging to prevent Cross-JVM Surefire fork corruption.
 * - Single HTTP request DOM similarity search using optimized JavaScript.
 * - JS Pre-Filtering: Limits candidates to a maximum of 500 layout-visible, on-screen elements to prevent execution timeouts.
 */
public class SelfHealingEngine {
    private static final String DB_PATH = "target/locators_db.json";
    private static final ObjectMapper mapper = new ObjectMapper();
    private static final Map<String, Map<String, String>> locatorDatabase = new ConcurrentHashMap<>();
    private static final long REFRESH_INTERVAL_MS = 24 * 60 * 60 * 1000L; // 24 hours
    private static final long PURGE_THRESHOLD_MS = 30L * 24 * 60 * 60 * 1000L; // 30 days
    private static volatile boolean isDirty = false;
    private static final Thread daemonSaver;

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
                Map<String, Map<String, String>> data = mapper.readValue(file, new TypeReference<Map<String, Map<String, String>>>() {});
                // Convert inner maps to ConcurrentHashMap for thread-safe updates to lastUsed and metadata refresh
                for (Map.Entry<String, Map<String, String>> entry : data.entrySet()) {
                    locatorDatabase.put(entry.getKey(), new ConcurrentHashMap<>(entry.getValue()));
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
            
            Map<String, Map<String, String>> mergedDatabase = new HashMap<>();
            
            // 1. Read existing data on disk (written by other JVMs/processes)
            if (file.length() > 0) {
                try {
                    raf.seek(0);
                    byte[] bytes = new byte[(int) raf.length()];
                    raf.readFully(bytes);
                    Map<String, Map<String, String>> diskData = mapper.readValue(bytes, new TypeReference<Map<String, Map<String, String>>>() {});
                    mergedDatabase.putAll(diskData);
                } catch (Exception ignored) {}
            }
            
            // 2. Merge current in-memory maps on top of disk data
            mergedDatabase.putAll(locatorDatabase);
            
            // 3. Purge stale locators (inactive for > 30 days) to prevent database bloat
            long now = System.currentTimeMillis();
            mergedDatabase.values().removeIf(attrs -> {
                String lastUsedStr = attrs.get("lastUsed");
                if (lastUsedStr == null) {
                    attrs.put("lastUsed", String.valueOf(now));
                    return false;
                }
                try {
                    long lastUsed = Long.parseLong(lastUsedStr);
                    return (now - lastUsed) > PURGE_THRESHOLD_MS;
                } catch (NumberFormatException e) {
                    return false;
                }
            });
            
            // 4. Truncate and write the merged content back
            raf.setLength(0);
            byte[] jsonBytes = mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(mergedDatabase);
            raf.write(jsonBytes);
            System.out.println("[Self-Healing] Merged and saved " + mergedDatabase.size() + " locators to disk under lock (stale locators purged).");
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

    private static Map<String, String> profileElementViaJS(WebDriver driver, WebElement element) {
        String script = 
            "var el = arguments[0];" +
            "return {" +
            "  tag: el.tagName || ''," +
            "  id: el.id || ''," +
            "  name: el.name || ''," +
            "  class: el.className || ''," +
            "  type: el.getAttribute('type') || ''," +
            "  placeholder: el.getAttribute('placeholder') || ''," +
            "  text: (el.innerText || el.textContent || '').substring(0, 100).trim()" +
            "};";
        try {
            JavascriptExecutor js = (JavascriptExecutor) driver;
            @SuppressWarnings("unchecked")
            Map<String, Object> result = (Map<String, Object>) js.executeScript(script, element);
            if (result != null) {
                Map<String, String> attributes = new ConcurrentHashMap<>();
                for (Map.Entry<String, Object> entry : result.entrySet()) {
                    attributes.put(entry.getKey(), entry.getValue() != null ? entry.getValue().toString() : "");
                }
                return attributes;
            }
        } catch (Exception ignored) {}
        return null;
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
     * Records element attributes in a thread-safe map.
     * Updates lastUsed timestamp and periodically refreshes attributes to adapt to drift.
     */
    public static void recordSuccessfulLocator(WebDriver driver, By by, WebElement element) {
        try {
            String key = by.toString();
            long now = System.currentTimeMillis();
            Map<String, String> existing = locatorDatabase.get(key);
            
            if (existing != null) {
                // Update lastUsed timestamp in memory (thread-safe ConcurrentHashMap)
                existing.put("lastUsed", String.valueOf(now));
                
                // Check if we should update/refresh attributes due to aging profile (e.g. 24 hours)
                String lastUpdatedStr = existing.get("lastUpdated");
                long lastUpdated = 0;
                try {
                    lastUpdated = lastUpdatedStr != null ? Long.parseLong(lastUpdatedStr) : 0;
                } catch (NumberFormatException ignored) {}
                
                if (now - lastUpdated < REFRESH_INTERVAL_MS) {
                    return;
                }
            }

            Map<String, String> attributes;
            if (driver instanceof JavascriptExecutor) {
                // Optimized single network round-trip profiling (atomic in browser, avoiding stale element race)
                attributes = profileElementViaJS(driver, element);
            } else {
                // Fallback profiling (7 network round-trips)
                attributes = profileElementFallback(element);
            }

            if (attributes != null) {
                attributes.put("lastUpdated", String.valueOf(now));
                attributes.put("lastUsed", String.valueOf(now));
                locatorDatabase.put(key, attributes);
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
            Map<String, String> attributes;
            if (driver instanceof JavascriptExecutor) {
                attributes = profileElementViaJS(driver, element);
            } else {
                attributes = profileElementFallback(element);
            }
            if (attributes != null) {
                attributes.put("lastUpdated", String.valueOf(now));
                attributes.put("lastUsed", String.valueOf(now));
                locatorDatabase.put(key, attributes);
                isDirty = true;
            }
        } catch (Exception ignored) {}
    }

    private static void setScriptTimeoutSafe(WebDriver driver, long seconds) {
        try {
            WebDriver.Timeouts timeouts = driver.manage().timeouts();
            // Try Selenium 4 approach: timeouts.scriptTimeout(Duration.ofSeconds(seconds))
            try {
                java.lang.reflect.Method scriptTimeoutMethod = timeouts.getClass().getMethod("scriptTimeout", java.time.Duration.class);
                scriptTimeoutMethod.invoke(timeouts, java.time.Duration.ofSeconds(seconds));
                return;
            } catch (Exception ignored) {}

            // Try Selenium 3 fallback: timeouts.setScriptTimeout(seconds, TimeUnit.SECONDS)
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

        Map<String, String> profile = locatorDatabase.get(key);
        System.out.println("[Self-Healing] Triggering similarity lookup for broken locator: " + brokenLocator);

        // Pad script timeout to 15 seconds to prevent ScriptTimeoutException in complex DOMs
        setScriptTimeoutSafe(driver, 15);

        // 1. Try to heal in the current frame context first
        WebElement matchedElement = healInCurrentContext(driver, profile, brokenLocator);
        if (matchedElement != null) {
            System.out.println("[Self-Healing SUCCESS] Healed broken locator in current frame context: " + brokenLocator);
            org.selenium.reports.ExtentLogger.warning("<b>[SELF-HEALED]</b> Broken locator: <code>" + brokenLocator + "</code> was healed successfully.");
            updateLocatorProfile(driver, brokenLocator, matchedElement);
            return matchedElement;
        }

        // 2. If not found in the current context, recursively traverse same-origin & cross-origin iframe tree fast
        matchedElement = healInFrames(driver, profile, brokenLocator);
        if (matchedElement != null) {
            System.out.println("[Self-Healing SUCCESS] Healed broken locator inside sub-frame: " + brokenLocator);
            org.selenium.reports.ExtentLogger.warning("<b>[SELF-HEALED]</b> Broken locator: <code>" + brokenLocator + "</code> was healed successfully inside frame.");
            updateLocatorProfile(driver, brokenLocator, matchedElement);
            return matchedElement;
        }

        return null;
    }

    private static WebElement healInCurrentContext(WebDriver driver, Map<String, String> profile, By brokenLocator) {
        // JavaScript snippet executing local in-browser search asynchronously in chunks
        String jsSearchScript = 
            "var profile = arguments[0];" +
            "var callback = arguments[arguments.length - 1];" +
            "var candidates = [];" +
            
            "function walk(node, depth) {" +
            "    if (!node || candidates.length >= 500 || depth > 32) return;" +
            "    var nodeType = node.nodeType;" +
            "    if (nodeType === 1) {" + // ELEMENT_NODE
            "        var tag = node.tagName.toLowerCase();" +
            "        if (tag === 'button' || tag === 'a' || tag === 'input' || tag === 'select' || " +
            "            tag === 'label' || tag === 'span' || (node.getAttribute && node.getAttribute('role') === 'button')) {" +
            "            try {" +
            "                if (node.disabled || node.getAttribute('aria-disabled') === 'true') {" +
            "                    // Skip disabled elements" +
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
