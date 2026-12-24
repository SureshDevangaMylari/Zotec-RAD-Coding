package com.wl.zotecAgent;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Frame;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.options.Timing;

/**
 * Starts Chrome with the real user profile over CDP so installed extensions
 * remain available, then runs {@link FlowText}.
 */
@Service
public class BotService {

    private static final Logger log = LoggerFactory.getLogger(BotService.class);

    /** For legacy static {@link #stopBot()} callers (AgentPollingService). */
    private static volatile BotService instance;

	private final Flow flow;
	private final FlowText flowText;

    @Value("${flow.agent-id:698ae5c9b0bf82d7668c29c8}")
    private String defaultAgentId;

    /** Empty = default OS Chrome profile (source for sync / Windows CDP). */
    @Value("${zotec.chrome.user-data-dir:}")
    private String chromeUserDataDir;

    @Value("${zotec.chrome.profile-directory:Default}")
    private String chromeProfileDirectory;

    @Value("${zotec.chrome.debugging-port:9222}")
    private int chromeDebuggingPort;

    /** Optional override, e.g. /usr/bin/google-chrome-stable on Ubuntu. */
    @Value("${zotec.chrome.executable:}")
    private String chromeExecutable;

    @Value("${zotec.portal.URL:https://radcoding.zotecpartners.com/}")
    private String zotecPortalUrl;

    private Thread botThread;
    private volatile boolean running = false;
    private volatile boolean stopRequested = false;

    private Playwright playwright;
    private Browser browser;
    private BrowserContext context;
    private Page page;
    private Process chromeProcess;

	private volatile String activeChartType;
	private volatile List<String> activeClients = List.of();

	public BotService(Flow flow, FlowText flowText) {
		this.flow = flow;
		this.flowText = flowText;
		instance = this;
	}

    public boolean isRunning() {
	return running;
    }

    public boolean isStopRequested() {
	return stopRequested;
    }

	public String getActiveChartType() {
		return activeChartType;
	}

	public List<String> getActiveClients() {
		return activeClients == null ? List.of() : List.copyOf(activeClients);
	}


	/**
     * Entry used by {@link FlowStartupRunner} / agent polling — launches Chrome with
     * the user profile (extensions kept) via CDP, then runs FlowText.
     */
    public void startBot(List<?> data, String bulkId, String agentId) {
		startBotFromUi("Text", AllowedClients.orderedEntries(), agentId);
    }

	public synchronized boolean startBotFromUi(String chartType, List<String> clients) {
		return startBotFromUi(chartType, clients, defaultAgentId);
	}


	public synchronized boolean startBotFromUi(String chartType, List<String> clients, String agentId) {
		if (running) {
			log.warn("Bot already running");
			return false;
		}
		if (clients == null || clients.isEmpty()) {
			log.warn("No clients provided — refuse start");
			return false;
		}

		final String type = chartType != null ? chartType.trim() : "Text";
		final List<String> selected = Collections.unmodifiableList(new ArrayList<>(clients));
		final String aid = (agentId != null && !agentId.isBlank()) ? agentId : defaultAgentId;

		running = true;
		stopRequested = false;
		activeChartType = type;
		activeClients = selected;

		botThread = new Thread(() -> {
			try {
				log.info("Bot STARTED chartType={} clients={}", type, selected.size());

				playwright = Playwright.create();
				launchChromeWithUserProfile();
				applyCookieKeepWindow();

				log.info("Logging into Zotec and continuing Flow (chartType={})", type);
				if ("Image".equalsIgnoreCase(type)) {
					flow.Start(context, aid, selected);
				} else {
					flowText.Start(context, aid, selected);
				}
				Thread.sleep(1000);
			} catch (Exception e) {
				if (!stopRequested) {
					log.error("Bot run failed", e);
				} else {
					log.info("Bot stopped: {}", e.getMessage());
				}
			} finally {
				cleanup();
				running = false;
				stopRequested = false;
				activeChartType = null;
				activeClients = List.of();
				log.info("Bot Thread Exited");
			}
		}, "zotec-bot");

		botThread.start();
		return true;
	}


    /**
     * Windows: real Chrome User Data + detached CDP.
     * Linux: first start copies the real profile into a non-default agent dir (CDP is
     * ignored on ~/.config/google-chrome). Later starts reuse that dir so cookies
     * survive Chrome being closed.
     */
    private void launchChromeWithUserProfile() throws Exception {
	Path sourceUserData = resolveChromeUserDataDir();
	if (!Files.isDirectory(sourceUserData)) {
	    throw new IllegalStateException(
		    "Chrome user-data-dir not found: " + sourceUserData.toAbsolutePath()
			    + " — set zotec.chrome.user-data-dir in application.properties");
	}

	String profile = (chromeProfileDirectory != null && !chromeProfileDirectory.isBlank())
		? chromeProfileDirectory.trim()
		: "Default";
	Path chromeExe = resolveChromeExecutable();

	ensureChromeClosedForProfileLaunch(sourceUserData);

	if (isWindows()) {
	    launchViaCdp(chromeExe, sourceUserData, profile, "Windows");
	} else {
	    requireDisplayForLinux();
	    Path agentUserData = resolveLinuxAgentUserDataDir();
	    if (isLinuxAgentProfileReady(agentUserData, profile)) {
		log.info(
			"Reusing Linux agent Chrome profile at {} — skip copy so cookies survive stop",
			agentUserData.toAbsolutePath());
	    } else {
		syncChromeProfileForLinux(sourceUserData, agentUserData);
	    }
	    ensureChromeClosedForProfileLaunch(agentUserData);
	    launchViaCdp(chromeExe, agentUserData, profile, "Linux");
	}
    }

    private void requireDisplayForLinux() {
	String display = System.getenv("DISPLAY");
	if (display == null || display.isBlank()) {
	    throw new IllegalStateException(
		    "DISPLAY is not set. On Ubuntu the bot needs a GUI/VNC session "
			    + "(e.g. export DISPLAY=:0). Playwright deps alone are not enough.");
	}
	log.info("Linux DISPLAY={}", display);
    }

    /**
     * Non-default profile path so Chrome enables --remote-debugging-port on Linux.
     */
    private Path resolveLinuxAgentUserDataDir() throws Exception {
	String home = System.getProperty("user.home", ".");
	Path agent = Paths.get(home, ".config", "zotec-agent-chrome");
	Files.createDirectories(agent);
	return agent;
    }

    /** True after the first profile copy, so later starts do not overwrite cookies. */
    private boolean isLinuxAgentProfileReady(Path agentUserData, String profile) {
	return Files.isRegularFile(agentUserData.resolve("Local State"))
		&& Files.isDirectory(agentUserData.resolve(profile));
    }

    /**
     * Copy cookies/extensions/session from normal Chrome into the agent profile dir.
     */
    private void syncChromeProfileForLinux(Path source, Path dest) throws Exception {
	log.info("Syncing Chrome profile {} → {} (so extensions/session work with CDP)",
		source.toAbsolutePath(), dest.toAbsolutePath());
	ProcessBuilder pb = new ProcessBuilder(
		"rsync", "-a",
		"--delete",
		"--exclude=SingletonLock",
		"--exclude=SingletonCookie",
		"--exclude=SingletonSocket",
		"--exclude=Crashpad",
		"--exclude=BrowserMetrics",
		"--exclude=ShaderCache",
		"--exclude=GrShaderCache",
		"--exclude=GraphiteDawnCache",
		source.toAbsolutePath() + "/",
		dest.toAbsolutePath() + "/");
	pb.redirectErrorStream(true);
	Process p = pb.start();
	boolean finished = p.waitFor(10, TimeUnit.MINUTES);
	if (!finished) {
	    p.destroyForcibly();
	    throw new IllegalStateException("Timed out syncing Chrome profile with rsync");
	}
	if (p.exitValue() != 0) {
	    log.warn("rsync exit={} — trying cp -a", p.exitValue());
	    ProcessBuilder cp = new ProcessBuilder("bash", "-lc",
		    "mkdir -p '" + dest.toAbsolutePath() + "' && "
			    + "cp -a '" + source.toAbsolutePath() + "/.' '" + dest.toAbsolutePath() + "/'");
	    cp.redirectErrorStream(true);
	    Process cpProc = cp.start();
	    if (!cpProc.waitFor(10, TimeUnit.MINUTES) || cpProc.exitValue() != 0) {
		throw new IllegalStateException(
			"Could not sync Chrome profile (install rsync: sudo apt-get install -y rsync)");
	    }
	}
	Files.deleteIfExists(dest.resolve("SingletonLock"));
	Files.deleteIfExists(dest.resolve("SingletonCookie"));
	Files.deleteIfExists(dest.resolve("SingletonSocket"));
	log.info("Chrome profile sync complete");
    }

    private void launchViaCdp(Path chromeExe, Path userData, String profile, String osLabel)
	    throws Exception {
	int port = chromeDebuggingPort > 0 ? chromeDebuggingPort : 9222;
	String cdpUrl = "http://127.0.0.1:" + port;

	if (isCdpReady(cdpUrl)) {
	    log.info("CDP already available at {} — attaching", cdpUrl);
	    attachPlaywrightToCdp(cdpUrl);
	    return;
	}

	List<String> chromeArgs = new ArrayList<>();
	chromeArgs.add("--remote-debugging-port=" + port);
	chromeArgs.add("--remote-allow-origins=*");
	chromeArgs.add("--user-data-dir=" + userData.toAbsolutePath());
	chromeArgs.add("--profile-directory=" + profile);
	chromeArgs.add("--start-maximized");
	chromeArgs.add("--no-default-browser-check");
	if (!isWindows()) {
	    chromeArgs.add("--disable-dev-shm-usage");
	    chromeArgs.add("--no-sandbox");
	}

	log.info("Starting {} Chrome (detached + CDP) exe={} userDataDir={} profile={} cdp={}",
		osLabel, chromeExe, userData.toAbsolutePath(), profile, cdpUrl);

	if (isWindows()) {
	    startChromeDetachedWindows(chromeExe, chromeArgs);
	} else {
	    startChromeDetachedUnix(chromeExe, chromeArgs);
	}

	waitForCdpReady(cdpUrl, 60_000);
	attachPlaywrightToCdp(cdpUrl);
	log.info("Chrome attached via CDP — continuing to Zotec login / Flow");
    }

    private void startChromeDetachedWindows(Path chromeExe, List<String> chromeArgs) throws Exception {
	StringBuilder argList = new StringBuilder();
	for (int i = 0; i < chromeArgs.size(); i++) {
	    if (i > 0) {
		argList.append(',');
	    }
	    argList.append('\'').append(chromeArgs.get(i).replace("'", "''")).append('\'');
	}
	String exe = chromeExe.toAbsolutePath().toString().replace("'", "''");
	String ps = "Start-Process -FilePath '" + exe + "' -ArgumentList @(" + argList + ")";
	ProcessBuilder pb = new ProcessBuilder(
		"powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", ps);
	pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
	pb.redirectError(ProcessBuilder.Redirect.DISCARD);
	Process launcher = pb.start();
	launcher.waitFor(20, TimeUnit.SECONDS);
	chromeProcess = null;
    }

    private void startChromeDetachedUnix(Path chromeExe, List<String> chromeArgs) throws Exception {
	List<String> cmd = new ArrayList<>();
	cmd.add("setsid");
	cmd.add(chromeExe.toAbsolutePath().toString());
	cmd.addAll(chromeArgs);
	ProcessBuilder pb = new ProcessBuilder(cmd);
	pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
	pb.redirectError(ProcessBuilder.Redirect.DISCARD);
	try {
	    chromeProcess = pb.start();
	} catch (Exception e) {
	    List<String> fallback = new ArrayList<>();
	    fallback.add(chromeExe.toAbsolutePath().toString());
	    fallback.addAll(chromeArgs);
	    chromeProcess = new ProcessBuilder(fallback)
		    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
		    .redirectError(ProcessBuilder.Redirect.DISCARD)
		    .start();
	}
    }

    private void attachPlaywrightToCdp(String cdpUrl) {
	browser = playwright.chromium().connectOverCDP(cdpUrl);
	if (browser.contexts().isEmpty()) {
	    throw new IllegalStateException("Chrome CDP connected but no browser contexts available");
	}
	context = browser.contexts().get(0);
	if (!context.pages().isEmpty()) {
	    page = context.pages().get(0);
	} else {
	    page = context.newPage();
	}
	log.info("Playwright attached to Chrome (pages={})", context.pages().size());
		watchExtensionManager();
    }

    private void ensureChromeClosedForProfileLaunch(Path userData) throws InterruptedException {
	log.info("Closing existing Chrome so profile can start (profile data stays intact)");
	try {
	    if (isWindows()) {
		Process kill = new ProcessBuilder("taskkill", "/F", "/IM", "chrome.exe", "/T")
			.redirectOutput(ProcessBuilder.Redirect.DISCARD)
			.redirectError(ProcessBuilder.Redirect.DISCARD)
			.start();
		kill.waitFor(15, TimeUnit.SECONDS);
	    } else {
		for (String pattern : List.of("chrome", "google-chrome", "chromium", "chromium-browser")) {
		    try {
			new ProcessBuilder("pkill", "-f", pattern)
				.redirectOutput(ProcessBuilder.Redirect.DISCARD)
				.redirectError(ProcessBuilder.Redirect.DISCARD)
				.start()
				.waitFor(5, TimeUnit.SECONDS);
		    } catch (Exception ignored) {
		    }
		}
	    }
	} catch (Exception e) {
	    log.debug("kill chrome: {}", e.getMessage());
	}
	try {
	    Files.deleteIfExists(userData.resolve("SingletonLock"));
	    Files.deleteIfExists(userData.resolve("SingletonCookie"));
	    Files.deleteIfExists(userData.resolve("SingletonSocket"));
	} catch (Exception e) {
	    log.debug("clear Singleton*: {}", e.getMessage());
	}
	Thread.sleep(1500);
    }

    private boolean isCdpReady(String cdpUrl) {
	try {
	    HttpURLConnection conn = (HttpURLConnection) URI.create(cdpUrl + "/json/version").toURL()
		    .openConnection();
	    conn.setConnectTimeout(1000);
	    conn.setReadTimeout(1000);
	    conn.connect();
	    int code = conn.getResponseCode();
	    conn.disconnect();
	    return code >= 200 && code < 500;
	} catch (Exception e) {
	    return false;
	}
    }

    private void waitForCdpReady(String cdpUrl, long timeoutMs) throws InterruptedException {
	long deadline = System.currentTimeMillis() + timeoutMs;
	int attempts = 0;
	while (System.currentTimeMillis() < deadline) {
	    if (stopRequested) {
		throw new IllegalStateException("Stop requested while waiting for Chrome CDP");
	    }
	    if (chromeProcess != null && !chromeProcess.isAlive()) {
		log.warn("Chrome process exited early (code={}) while waiting for CDP",
			chromeProcess.exitValue());
		chromeProcess = null;
	    }
	    if (isCdpReady(cdpUrl)) {
		return;
	    }
	    attempts++;
	    if (attempts == 1 || attempts % 10 == 0) {
		log.info("Waiting for Chrome CDP at {} …", cdpUrl);
	    }
	    Thread.sleep(500);
	}
	throw new IllegalStateException("Timed out waiting for Chrome CDP at " + cdpUrl
		+ ". Check DISPLAY, close Chrome, and retry.");
    }

    private Path resolveChromeExecutable() {
	if (chromeExecutable != null && !chromeExecutable.isBlank()) {
	    Path configured = Paths.get(chromeExecutable.trim());
	    if (Files.isRegularFile(configured)) {
		return configured;
	    }
	    throw new IllegalStateException("zotec.chrome.executable not found: " + configured.toAbsolutePath());
	}

	List<Path> candidates = new ArrayList<>();
	if (isWindows()) {
	    String pf = System.getenv("ProgramFiles");
	    String pf86 = System.getenv("ProgramFiles(x86)");
	    String local = System.getenv("LOCALAPPDATA");
	    if (pf != null) {
		candidates.add(Paths.get(pf, "Google", "Chrome", "Application", "chrome.exe"));
	    }
	    if (pf86 != null) {
		candidates.add(Paths.get(pf86, "Google", "Chrome", "Application", "chrome.exe"));
	    }
	    if (local != null) {
		candidates.add(Paths.get(local, "Google", "Chrome", "Application", "chrome.exe"));
	    }
	    candidates.add(Paths.get("C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe"));
	    candidates.add(Paths.get("C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe"));
	} else if (isMac()) {
	    candidates.add(Paths.get("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"));
	    candidates.add(Paths.get("/Applications/Chromium.app/Contents/MacOS/Chromium"));
	} else {
	    candidates.add(Paths.get("/usr/bin/google-chrome"));
	    candidates.add(Paths.get("/usr/bin/google-chrome-stable"));
	    candidates.add(Paths.get("/usr/bin/chromium-browser"));
	    candidates.add(Paths.get("/usr/bin/chromium"));
	    candidates.add(Paths.get("/snap/bin/chromium"));
	    String pathEnv = System.getenv("PATH");
	    if (pathEnv != null) {
		for (String dir : pathEnv.split(Pattern.quote(File.pathSeparator))) {
		    if (dir.isBlank()) {
			continue;
		    }
		    candidates.add(Paths.get(dir, "google-chrome"));
		    candidates.add(Paths.get(dir, "google-chrome-stable"));
		    candidates.add(Paths.get(dir, "chromium-browser"));
		    candidates.add(Paths.get(dir, "chromium"));
		}
	    }
	}
	for (Path p : candidates) {
	    if (Files.isRegularFile(p)) {
		return p;
	    }
	}
	throw new IllegalStateException(
		"Chrome/Chromium executable not found — install Google Chrome or set zotec.chrome.executable");
    }

    private Path resolveChromeUserDataDir() {
	if (chromeUserDataDir != null && !chromeUserDataDir.isBlank()) {
	    return Paths.get(chromeUserDataDir.trim());
	}
	String home = System.getProperty("user.home");
	if (home == null || home.isBlank()) {
	    home = ".";
	}
	List<Path> candidates = new ArrayList<>();
	if (isWindows()) {
	    String localAppData = System.getenv("LOCALAPPDATA");
	    if (localAppData == null || localAppData.isBlank()) {
		localAppData = home + File.separator + "AppData" + File.separator + "Local";
	    }
	    candidates.add(Paths.get(localAppData, "Google", "Chrome", "User Data"));
	} else if (isMac()) {
	    candidates.add(Paths.get(home, "Library", "Application Support", "Google", "Chrome"));
	    candidates.add(Paths.get(home, "Library", "Application Support", "Chromium"));
	} else {
	    candidates.add(Paths.get(home, ".config", "google-chrome"));
	    candidates.add(Paths.get(home, ".config", "chromium"));
	    candidates.add(Paths.get(home, "snap", "chromium", "common", "chromium"));
	}
	for (Path p : candidates) {
	    if (Files.isDirectory(p)) {
		return p;
	    }
	}
	return candidates.get(0);
    }

    private static boolean isWindows() {
	return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private static boolean isMac() {
	return System.getProperty("os.name", "").toLowerCase().contains("mac");
    }

    /** Legacy static entry used by {@link AgentPollingService}. */
    public static void stopBot() {
	BotService svc = instance;
	if (svc != null) {
	    svc.stopBotInstance();
	}
    }

    public synchronized void stopBotInstance() {
	log.info("Bot STOP requested");
	stopRequested = true;
	try {
	    if (context != null) {
		context.close();
	    } else if (browser != null) {
		browser.close();
	    }
	    if (playwright != null) {
		playwright.close();
	    }
	} catch (Exception e) {
	    log.debug("stopBot close: {}", e.getMessage());
	} finally {
	    destroyChromeProcess();
	    page = null;
	    context = null;
	    browser = null;
	    playwright = null;
	    if (botThread != null) {
		botThread.interrupt();
	    }
	    running = false;
	}
    }

    void cleanup() {
	try {
	    if (context != null) {
		context.close();
	    } else if (browser != null) {
		browser.close();
	    }
	    if (playwright != null) {
		playwright.close();
	    }
	} catch (Exception e) {
	    log.debug("cleanup: {}", e.getMessage());
	} finally {
	    destroyChromeProcess();
	    page = null;
	    context = null;
	    browser = null;
	    playwright = null;
	}
    }

    /**
     * Clear cookies only when a start finds the 10-minute keep window already over.
     * Stop and cleanup close Chrome and leave the profile cookies in place.
     */
    private void applyCookieKeepWindow() {
	if (CookieRetention.isExpired()) {
	    log.info("Cookie keep window ended at {} — clearing cookies before login",
		    CookieRetention.formatLocal(CookieRetention.deadline()));
	    clearZotecCookies("start");
	    saveCookieKeepTime("after clear");
	    log.info("Cookies cleared. Next keep window ends at {}",
		    CookieRetention.formatLocal(CookieRetention.deadline()));
	    return;
	}
	if (!CookieRetention.hasTimestamp()) {
	    saveCookieKeepTime("first start");
	    log.info("Keeping existing cookies. First keep window ends at {}",
		    CookieRetention.formatLocal(CookieRetention.deadline()));
	    return;
	}
	log.info("Inside cookie keep window until {} — leaving cookies in place",
		CookieRetention.formatLocal(CookieRetention.deadline()));
    }

    private void saveCookieKeepTime(String why) {
	try {
	    CookieRetention.markKeptNow();
	    log.info("Saved cookie keep time ({}) at {}", why, CookieRetention.timestampFile());
	} catch (Exception e) {
	    log.warn("Could not save cookie keep time ({}): {}", why, e.getMessage());
	}
    }

    /** Drop Zotec session data from the attached Chrome profile. */
    private void clearZotecCookies(String when) {
	try {
	    if (context == null) {
		return;
	    }
	    Page p = page;
	    if (p == null || p.isClosed()) {
		if (!context.pages().isEmpty()) {
		    p = context.pages().get(0);
		}
	    }
	    BrowserCacheClearer.clearZotecSiteOnly(context, p, zotecPortalUrl, when);
	} catch (Exception e) {
	    log.debug("clearZotecCookies at {}: {}", when, e.getMessage());
	}
    }

    private void destroyChromeProcess() {
	try {
	    if (chromeProcess != null) {
		chromeProcess.destroy();
		if (!chromeProcess.waitFor(5, TimeUnit.SECONDS)) {
		    chromeProcess.destroyForcibly();
		}
	    }
	} catch (Exception e) {
	    log.debug("destroyChromeProcess: {}", e.getMessage());
	} finally {
	    chromeProcess = null;
	}
	try {
	    if (isWindows()) {
		Process kill = new ProcessBuilder("taskkill", "/F", "/IM", "chrome.exe", "/T")
			.redirectOutput(ProcessBuilder.Redirect.DISCARD)
			.redirectError(ProcessBuilder.Redirect.DISCARD)
			.start();
		kill.waitFor(10, TimeUnit.SECONDS);
	    } else {
		for (String pattern : List.of("chrome", "google-chrome", "chromium")) {
		    try {
			new ProcessBuilder("pkill", "-f", pattern)
				.redirectOutput(ProcessBuilder.Redirect.DISCARD)
				.redirectError(ProcessBuilder.Redirect.DISCARD)
				.start()
				.waitFor(5, TimeUnit.SECONDS);
		    } catch (Exception ignored) {
		    }
		}
	    }
	} catch (Exception e) {
	    log.debug("kill chrome on destroy: {}", e.getMessage());
	}
    }

	//Watch the extension APIs when it hits "//extension-manager.waterlabs.ai" URL
	private void watchExtensionManager() {
		context.onResponse(response -> {
			try {
				String url = response.url();
				if (url != null && url.contains("://extension-manager.waterlabs.ai")) {
					log.info("extension-manager {} {} -> {}", response.request().method(), url,
							response.status());
				}
			} catch (Exception e) {
				log.debug("extension-manager response skipped: {}", e.getMessage());
			}
		});
		context.onRequestFailed(request -> {
			try {
				String url = request.url();
				if (url != null && url.contains("://extension-manager.waterlabs.ai")) {
					String errorMessage = extensionManagerRequestFailureMessage(request);
					log.error("Error occurred in API hit extension-manager.waterlabs.ai: {}", errorMessage);
					String[] toEmails = new String[]{"suresh.devangamylari@waterlabs.ai","Vignesh.Prabhu@waterlabs.ai","Lavakumar.Kuppulingam@waterlabs.ai"};
					try {
						EmailSender.sendEMail(toEmails, null, "TRCM - API Request error", errorMessage);
					} catch (Exception mailError) {
						log.warn("Failed to send extension-manager failure email:\n{}",
								completeErrorMessage(mailError), mailError);
					}
				}
			} catch (Exception e) {
				String errorMessage = "extension-manager failure handler error\n" + completeErrorMessage(e)
						+ "\n" + networkSnapshot(null);
				log.error("{}", errorMessage, e);
				try {
					String[] toEmails = new String[]{"suresh.devangamylari@waterlabs.ai","Vignesh.Prabhu@waterlabs.ai","Lavakumar.Kuppulingam@waterlabs.ai"};
					EmailSender.sendEMail(toEmails, null, "TRCM - API Request Handler error", errorMessage);
				} catch (Exception mailError) {
					log.warn("Failed to send extension-manager handler error email:\n{}",
							completeErrorMessage(mailError), mailError);
				}
			}
		});
	}

	private static String extensionManagerRequestFailureMessage(Request request) {
		StringBuilder sb = new StringBuilder();
		sb.append("extension-manager request failed\n");
		sb.append("method: ").append(nullToEmpty(request.method())).append('\n');
		sb.append("url: ").append(nullToEmpty(request.url())).append('\n');
		sb.append("failure: ").append(nullToEmpty(request.failure())).append('\n');
		sb.append("resourceType: ").append(nullToEmpty(request.resourceType())).append('\n');
		sb.append("navigation: ").append(request.isNavigationRequest()).append('\n');
		try {
			Frame frame = request.frame();
			if (frame != null) {
				sb.append("frameUrl: ").append(nullToEmpty(frame.url())).append('\n');
			}
		} catch (Exception frameError) {
			sb.append("frameUrl: unavailable (").append(completeErrorMessage(frameError)).append(")\n");
		}
		Request redirectedFrom = request.redirectedFrom();
		if (redirectedFrom != null) {
			sb.append("redirectedFrom: ").append(nullToEmpty(redirectedFrom.url())).append('\n');
		}
		Request redirectedTo = request.redirectedTo();
		if (redirectedTo != null) {
			sb.append("redirectedTo: ").append(nullToEmpty(redirectedTo.url())).append('\n');
		}
		Response response = request.response();
		if (response != null) {
			sb.append("responseStatus: ").append(response.status()).append(' ')
					.append(nullToEmpty(response.statusText())).append('\n');
		}
		try {
			Timing timing = request.timing();
			if (timing != null) {
				sb.append("dnsLookupMs: ").append(elapsedMs(timing.domainLookupStart, timing.domainLookupEnd))
						.append('\n');
				sb.append("connectMs: ").append(elapsedMs(timing.connectStart, timing.connectEnd)).append('\n');
			}
		} catch (Exception timingError) {
			sb.append("timing: unavailable (").append(timingError.getMessage()).append(")\n");
		}
		sb.append('\n').append(networkSnapshot(request.url()));
		return sb.toString();
	}

	private static String networkSnapshot(String requestUrl) {
		StringBuilder sb = new StringBuilder();
		sb.append("network\n");
		sb.append("time: ").append(ZonedDateTime.now()).append('\n');
		sb.append("hostName: ").append(localHostName()).append('\n');
		sb.append("os: ").append(System.getProperty("os.name", "")).append('\n');
		sb.append(networkInterfaces());
		sb.append(dnsServers());
		sb.append(defaultRoute());
		sb.append(vpnStatus());
		String lookupHost = hostFromUrl(requestUrl);
		if (lookupHost == null || lookupHost.isBlank()) {
			lookupHost = "extension-manager.waterlabs.ai";
		}
		sb.append("dnsLookup: ").append(lookupHost).append(" -> ").append(resolveHost(lookupHost)).append('\n');
		return sb.toString();
	}

	private static String localHostName() {
		try {
			return InetAddress.getLocalHost().getHostName();
		} catch (Exception e) {
			return System.getenv().getOrDefault("COMPUTERNAME",
					System.getenv().getOrDefault("HOSTNAME", "unknown"));
		}
	}

	private static String networkInterfaces() {
		StringBuilder sb = new StringBuilder();
		sb.append("interfaces:\n");
		try {
			Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
			if (nics == null) {
				sb.append("  unavailable\n");
				return sb.toString();
			}
			boolean any = false;
			while (nics.hasMoreElements()) {
				NetworkInterface nic = nics.nextElement();
				if (nic.isLoopback()) {
					continue;
				}
				any = true;
				sb.append("  ").append(nic.getName()).append(" | ").append(nullToEmpty(nic.getDisplayName()))
						.append(" | ").append(nic.isUp() ? "up" : "down");
				List<String> addresses = new ArrayList<>();
				nic.getInetAddresses().asIterator().forEachRemaining(addr -> {
					if (addr != null && addr.getHostAddress() != null && !addr.isLoopbackAddress()) {
						addresses.add(addr.getHostAddress());
					}
				});
				if (!addresses.isEmpty()) {
					sb.append(" | ").append(String.join(", ", addresses));
				}
				sb.append('\n');
			}
			if (!any) {
				sb.append("  none\n");
			}
		} catch (Exception e) {
			sb.append("  unavailable (").append(e.getMessage()).append(")\n");
		}
		return sb.toString();
	}

	private static String dnsServers() {
		if (isWindows()) {
			return "dnsServers:\n" + indentBlock(runCommand(List.of("netsh", "interface", "ip", "show", "dnsservers"), 5));
		}
		try {
			Path resolv = Path.of("/etc/resolv.conf");
			if (Files.exists(resolv)) {
				return "dnsServers:\n" + indentBlock(Files.readString(resolv));
			}
		} catch (Exception e) {
			return "dnsServers: unavailable (" + e.getMessage() + ")\n";
		}
		return "dnsServers: unavailable\n";
	}

	private static String defaultRoute() {
		if (isWindows()) {
			return "defaultRoute:\n" + indentBlock(runCommand(List.of("route", "print", "0.0.0.0"), 5));
		}
		return "defaultRoute:\n" + indentBlock(runCommand(List.of("ip", "route", "show", "default"), 5));
	}

	private static String vpnStatus() {
		StringBuilder sb = new StringBuilder();
		sb.append("vpn:\n");
		try {
			Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
			boolean found = false;
			if (nics != null) {
				while (nics.hasMoreElements()) {
					NetworkInterface nic = nics.nextElement();
					String label = (nullToEmpty(nic.getName()) + " " + nullToEmpty(nic.getDisplayName())).toLowerCase();
					if (label.contains("forti") || label.contains("vpn") || label.contains("tun")
							|| label.contains("ppp") || label.contains("wireguard")) {
						found = true;
						sb.append("  adapter ").append(nic.getName()).append(" | ")
								.append(nullToEmpty(nic.getDisplayName())).append(" | ")
								.append(nic.isUp() ? "up" : "down").append('\n');
					}
				}
			}
			if (!found) {
				sb.append("  adapter none\n");
			}
		} catch (Exception e) {
			sb.append("  adapter unavailable (").append(e.getMessage()).append(")\n");
		}
		if (isWindows()) {
			sb.append("  fortiClient: ")
					.append(runCommand(List.of("tasklist", "/FI", "IMAGENAME eq FortiSSLVPNdaemon.exe"), 5)
							.toLowerCase().contains("fortisslvpn") ? "running" : "not running")
					.append('\n');
		}
		return sb.toString();
	}

	private static String resolveHost(String host) {
		ExecutorService executor = Executors.newSingleThreadExecutor();
		try {
			Future<InetAddress[]> future = executor.submit(() -> InetAddress.getAllByName(host));
			InetAddress[] addresses = future.get(3, TimeUnit.SECONDS);
			List<String> values = new ArrayList<>();
			for (InetAddress address : addresses) {
				values.add(address.getHostAddress());
			}
			return values.isEmpty() ? "no address" : String.join(", ", values);
		} catch (Exception e) {
			return "failed (" + e.getClass().getSimpleName() + ": " + e.getMessage() + ")";
		} finally {
			executor.shutdownNow();
		}
	}

	private static String hostFromUrl(String url) {
		if (url == null || url.isBlank()) {
			return null;
		}
		try {
			return URI.create(url).getHost();
		} catch (Exception e) {
			return null;
		}
	}

	private static String elapsedMs(double start, double end) {
		if (start < 0 || end < 0) {
			return "n/a";
		}
		return String.format("%.0f", end - start);
	}

	private static String runCommand(List<String> command, int timeoutSeconds) {
		Process process = null;
		try {
			process = new ProcessBuilder(command).redirectErrorStream(true).start();
			boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
			if (!finished) {
				process.destroyForcibly();
				return "timed out: " + String.join(" ", command);
			}
			StringBuilder out = new StringBuilder();
			try (BufferedReader reader = new BufferedReader(
					new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
				String line;
				while ((line = reader.readLine()) != null) {
					if (out.length() > 0) {
						out.append('\n');
					}
					out.append(line);
				}
			}
			String text = out.toString().trim();
			return text.isEmpty() ? "(no output)" : text;
		} catch (Exception e) {
			return "unavailable (" + e.getMessage() + ")";
		} finally {
			if (process != null && process.isAlive()) {
				process.destroyForcibly();
			}
		}
	}

	private static String indentBlock(String text) {
		if (text == null || text.isBlank()) {
			return "  (empty)\n";
		}
		StringBuilder sb = new StringBuilder();
		for (String line : text.split("\\R")) {
			sb.append("  ").append(line).append('\n');
		}
		return sb.toString();
	}

	private static String completeErrorMessage(Throwable error) {
		if (error == null) {
			return "unknown error";
		}
		StringWriter sw = new StringWriter();
		error.printStackTrace(new PrintWriter(sw));
		return sw.toString();
	}

	private static String nullToEmpty(String value) {
		return value == null ? "" : value;
	}
}
