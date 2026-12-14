package com.wl.zotecAgent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;

/**
 * Remembers when Zotec cookies were last kept. A later bot start clears them
 * only after {@link #KEEP_MINUTES}. The timestamp is on disk so it survives
 * Chrome being closed.
 */
public final class CookieRetention {

    static final int KEEP_MINUTES = 24*60;

    private static final DateTimeFormatter LOCAL_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
	    .withZone(ZoneId.systemDefault());

    private CookieRetention() {
    }

    public static Path timestampFile() {
	String home = System.getProperty("user.home", ".");
	return Paths.get(home, ".zotec-rad-coding", "cookies-kept-at");
    }

    /**
     * @return true when a keep-time is stored and now is at or past that time plus
     *         {@link #KEEP_MINUTES}
     */
    public static boolean isExpired() {
	Instant kept = readKeptAt();
	if (kept == null) {
	    return false;
	}
	return !Instant.now().isBefore(kept.plus(KEEP_MINUTES, ChronoUnit.MINUTES));
    }

    public static boolean hasTimestamp() {
	return readKeptAt() != null;
    }

    /** End of the current keep window, or null when none is stored. */
    public static Instant deadline() {
	Instant kept = readKeptAt();
	if (kept == null) {
	    return null;
	}
	return kept.plus(KEEP_MINUTES, ChronoUnit.MINUTES);
    }

    public static String formatLocal(Instant instant) {
	if (instant == null) {
	    return "none";
	}
	return LOCAL_TIME.format(instant);
    }

    public static void markKeptNow() throws java.io.IOException {
	Path file = timestampFile();
	Path parent = file.getParent();
	if (parent != null) {
	    Files.createDirectories(parent);
	}
	Files.writeString(file, Long.toString(Instant.now().toEpochMilli()));
    }

    private static Instant readKeptAt() {
	Path file = timestampFile();
	if (!Files.isRegularFile(file)) {
	    return null;
	}
	try {
	    String text = Files.readString(file).trim();
	    if (text.isEmpty()) {
		return null;
	    }
	    return Instant.ofEpochMilli(Long.parseLong(text));
	} catch (Exception e) {
	    return null;
	}
    }
}
