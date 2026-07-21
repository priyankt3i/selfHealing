# Light Weight Enterprise-Grade Selenium Self-Healing Engine

An asynchronous, thread-safe, and highly optimized Selenium WebDriver decorator that dynamically heals broken element locators at runtime. It profiles element metadata during successful runs and uses a weighted similarity engine (incorporating **Levenshtein Distance** and **Jaccard Similarity**) to locate shifted or drifted elements when lookup failures occur.

---

## 🚀 Key Architectural Features

1. **Multi-Selector Proactive Profiling:** Generates and stores up to 15 different types of alternative XPath locators of varying stability (High, Medium, Low) in a single JavaScript execution round-trip during element profiling.
2. **Reinforcement Feedback Ranking (Fast-Path):** When a locator fails, the engine tries alternate cached locators sorted by Last Known Good (LKG) status and dynamic success scores first—bypassing the slow DOM-wide similarity matching. Successful locators get promoted (`score += 15`), while failing ones get demoted.
3. **Strict False-Positive Prevention:** Candidates found via alternative locators are validated using a Java-native similarity checker (comparing tag names, Jaccard text/class similarity, and Dynamic ID Levenshtein distance) to ensure they meet a strict match threshold ($\ge 0.65$) before interaction.
4. **StaleElementReference Neutralization (Atomic JS Profiling):** Condenses element profile extraction from 7 sequential WebDriver HTTP requests into a single, atomic JavaScript payload. This drastically shrinks the DOM detachment race window and speeds up successful tests by eliminating multiple network round-trips.
5. **Same-Origin & Cross-Origin iFrame Traversal:** Context switching uses Selenium's native frame-switching commands, which operate above the page-script security boundary—so it works uniformly for same-origin and cross-origin frames without special handling. Fast-frame checking is executed in JS to prevent blocking on global implicit waits.
6. **Shadow DOM Piercing:** Uses a custom recursive Depth-First Search (DFS) walker inside the browser to collect candidate elements from open `shadowRoot` trees.
7. **Asynchronous yielding (No Main-Thread Blocking):** Candidate evaluations are run in chunks of 50 via `executeAsyncScript` and yielded back to the browser's thread using `setTimeout(..., 0)` to prevent UI freezes.
8. **No-Congestion JVM Database Saver (Daemon Saver):** Keeps a volatile dirty bit in memory, utilizing a background daemon thread that flushes locator profile maps to disk every 2 seconds. Shutdown hooks exit immediately if no new changes were made in the last 2 seconds.
9. **Concurrent JVM Safety (Multi-Process Locking):** Employs exclusive `FileLock` mechanisms to allow multiple parallel test JVM forks (e.g. Maven Surefire) to safely merge locator updates without file corruption.
10. **Database Garbage Collection:** Tracks active usage via `lastUsed` timestamps and automatically prunes stale locators that have been inactive or unreferenced for more than 30 days.

---

## 🛠️ How to Setup

### 1. Project Dependencies

Ensure you have the following dependencies in your `pom.xml` (for Maven) or equivalent build script:

```xml
<dependencies>
    <!-- Selenium Java Client -->
    <dependency>
        <groupId>org.seleniumhq.selenium</groupId>
        <artifactId>selenium-java</artifactId>
        <version>4.12.0</version>
    </dependency>

    <!-- Jackson Databind (For Locator Database Storage) -->
    <dependency>
        <groupId>com.fasterxml.jackson.core</groupId>
        <artifactId>jackson-databind</artifactId>
        <version>2.15.2</version>
    </dependency>
</dependencies>
```

### 2. Add Engine Files to Your Framework

Place the following files in your test automation framework structure under the package `org.selenium.base.selfhealing`:
- `SelfHealingEngine.java` (Heuristics Similarity & Multi-Selector Engine)
- `SelfHealingWebDriver.java` (WebDriver Wrapper / Interceptor)

---

## 💻 How to Use

To enable self-healing, wrap your standard `WebDriver` instance using `SelfHealingWebDriver.wrap(driver)` before executing your test commands:

```java
package org.selenium.tests;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openqa.selenium.By;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.chrome.ChromeDriver;
import org.selenium.base.selfhealing.SelfHealingWebDriver;

public class SampleLoginTest {
    private WebDriver driver;

    @BeforeEach
    public void setUp() {
        // Initialize the raw WebDriver
        WebDriver rawDriver = new ChromeDriver();
        
        // Wrap it with the Self-Healing Decorator
        driver = SelfHealingWebDriver.wrap(rawDriver);
        
        driver.manage().window().maximize();
    }

    @Test
    public void testSuccessfulLogin() {
        driver.get("https://example.com/login");

        // The wrapper automatically profiles this button and creates 15 alternate locators
        WebElement loginBtn = driver.findElement(By.id("submit-login-button-v1"));
        loginBtn.click();
    }

    @Test
    public void testHealedLogin() {
        driver.get("https://example.com/login");

        // In a new release, if ID drifts to "submit-login-button-v2", findElement will fail,
        // trigger the healing engine, lookup alternate locators from JSON DB, 
        // find a match (e.g. data-testid or placeholder xpath), validate it, 
        // mark it as Last Known Good (LKG), and return it.
        WebElement loginBtn = driver.findElement(By.id("submit-login-button-v1"));
        loginBtn.click();
    }

    @AfterEach
    public void tearDown() {
        if (driver != null) {
            driver.quit(); // Shutdown hook handles clean and safe profile persistence
        }
    }
}
```

---

## ⚙️ Configuration & Customization

The engine has several pre-configured constants in [SelfHealingEngine.java](SelfHealingEngine.java) that you can tune based on your framework requirements:

* **`DB_PATH`** (Default: `"target/locators_db.json"`): The destination file where learned locators are saved.
* **`REFRESH_INTERVAL_MS`** (Default: `24 hours`): How often the engine forces a profiling refresh on a successful locator to capture progressive drift.
* **`PURGE_THRESHOLD_MS`** (Default: `30 days`): Timeframe of locator inactivity after which a dead locator is removed from the json database during merge-saving.
* **Similarity Threshold** (Default: `0.75` for DOM walk, `0.65` for Alternate Validation): The minimum score required to trigger a healing action.

### Database Schema Format (`locators_db.json`)

The engine maintains a structured JSON profile for each target element, containing its historic attributes and a list of ranked alternatives:

```json
{
  "By.id: submit-login-button-v1": {
    "profile": {
      "tag": "button",
      "id": "submit-login-button-v1",
      "name": "login",
      "class": "btn btn-primary",
      "text": "Log In",
      "type": "submit",
      "placeholder": "",
      "lastUpdated": 1719878292000
    },
    "alternateLocators": [
      {
        "type": "DATA_ATTRIBUTE",
        "value": "//button[@data-testid=\"login-submit\"]",
        "stability": "HIGH",
        "score": 110,
        "successes": 1,
        "failures": 0,
        "lastKnownGood": true
      },
      {
        "type": "TEXT",
        "value": "//button[normalize-space()=\"Log In\"]",
        "stability": "MEDIUM",
        "score": 80,
        "successes": 0,
        "failures": 0,
        "lastKnownGood": false
      }
    ],
    "lastUsed": 1719878292000
  }
}
```

---

Here is a breakdown of the specific advantages a self-healing wrapper provides:

### 1. Automated Fallback via Fuzzy Matching

When the raw WebDriver fails to find an element, the self-healing wrapper catches that exception instead of crashing the test. It then uses the profile it built during previous successful runs (which captured the element's tag, nearby text, surrounding classes, and coordinates) to run a similarity algorithm. If it finds a 95% match for the missing button, it interacts with that new element and allows the test to pass.

### 2. Zero-Refactoring Integration

The brilliance of the Decorator pattern used in your code snippet is that it is a drop-in replacement.

* **Without it:** If you wanted to build in retries or alternate locators, you would have to rewrite thousands of `driver.findElement()` calls across all your Page Object Models.
* **With it:** You wrap the driver exactly once during initialization (`SelfHealingWebDriver.wrap(rawDriver)`). Every subsequent standard Selenium command automatically inherits the healing capability without altering your existing test logic.

### 3. Pipeline Stability

UI developers frequently push minor structural changes—like updating a CSS framework, dynamically generating IDs (e.g., React or Angular), or running A/B tests. A self-healing engine absorbs these minor mutations. The tests keep passing in the nightly pipeline, and instead of a red build, the engine simply logs a warning to the reporting tool (like `ExtentLogger`) noting that the locator has drifted and should be updated eventually.

### 4. Self-Learning Memory

As shown in your `testSuccessfulLogin` method, the engine doesn't just heal; it learns. Every time a test runs successfully, the wrapper silently extracts the DOM attributes of the targeted elements and updates its internal database. This means its understanding of the page evolves alongside the application.

---

### The Reality Check

To balance this out, standard Selenium does have one advantage over this setup: **Raw Speed.**

A self-healing engine adds computational overhead. Profiling elements on successful clicks takes milliseconds, and running a DOM-traversal similarity engine during a failure takes even longer. However, most enterprise engineering teams happily trade a few milliseconds of execution time for a massive reduction in manual test maintenance.
