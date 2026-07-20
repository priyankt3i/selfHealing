package org.selenium.base.selfhealing;

import org.openqa.selenium.*;
import org.openqa.selenium.interactions.Interactive;
import org.openqa.selenium.interactions.Sequence;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * A custom decorator/wrapper that implements all major Selenium interfaces.
 * Intercepts lookups and runs the heuristic self-healing engine on failure.
 */
public class SelfHealingWebDriver implements WebDriver, JavascriptExecutor, TakesScreenshot, Interactive, HasCapabilities {
    private final WebDriver delegate;

    public SelfHealingWebDriver(WebDriver delegate) {
        this.delegate = delegate;
    }

    public static WebDriver wrap(WebDriver driver) {
        if (driver instanceof SelfHealingWebDriver) {
            return driver;
        }
        return new SelfHealingWebDriver(driver);
    }

    public WebDriver getDelegate() {
        return delegate;
    }

    @Override
    public WebElement findElement(By by) {
        try {
            WebElement element = delegate.findElement(by);
            // Record elements attributes on successful lookup to learn for future runs
            SelfHealingEngine.recordSuccessfulLocator(delegate, by, element);
            return element;
        } catch (NoSuchElementException | TimeoutException e) {
            System.out.println("[Self-Healing] Primary locator failed: " + by);
            WebElement healedElement = SelfHealingEngine.heal(delegate, by);
            if (healedElement != null) {
                return healedElement;
            }
            throw e; // Re-throw original exception if healing fails
        }
    }

    @Override
    public List<WebElement> findElements(By by) {
        List<WebElement> elements = delegate.findElements(by);
        if (elements.isEmpty()) {
            List<WebElement> healed = SelfHealingEngine.healMultiple(delegate, by);
            if (healed != null && !healed.isEmpty()) {
                return healed;
            }
        }
        return elements;
    }

    // --- Delegate Methods for WebDriver ---
    @Override public void get(String url) { delegate.get(url); }
    @Override public String getCurrentUrl() { return delegate.getCurrentUrl(); }
    @Override public String getTitle() { return delegate.getTitle(); }
    @Override public String getPageSource() { return delegate.getPageSource(); }
    @Override public void close() { delegate.close(); }
    @Override public void quit() { delegate.quit(); }
    @Override public Set<String> getWindowHandles() { return delegate.getWindowHandles(); }
    @Override public String getWindowHandle() { return delegate.getWindowHandle(); }
    @Override public TargetLocator switchTo() { return delegate.switchTo(); }
    @Override public Navigation navigate() { return delegate.navigate(); }
    @Override public Options manage() { return delegate.manage(); }

    // --- Delegate Methods for JavascriptExecutor ---
    @Override
    public Object executeScript(String script, Object... args) {
        return ((JavascriptExecutor) delegate).executeScript(script, args);
    }
    @Override
    public Object executeAsyncScript(String script, Object... args) {
        return ((JavascriptExecutor) delegate).executeAsyncScript(script, args);
    }

    // --- Delegate Methods for TakesScreenshot ---
    @Override
    public <X> X getScreenshotAs(OutputType<X> target) throws WebDriverException {
        return ((TakesScreenshot) delegate).getScreenshotAs(target);
    }

    // --- Delegate Methods for Interactive (Actions) ---
    @Override
    public void perform(Collection<Sequence> actions) {
        ((Interactive) delegate).perform(actions);
    }
    @Override
    public void resetInputState() {
        ((Interactive) delegate).resetInputState();
    }

    // --- Delegate Methods for HasCapabilities ---
    @Override
    public Capabilities getCapabilities() {
        return ((HasCapabilities) delegate).getCapabilities();
    }
}
