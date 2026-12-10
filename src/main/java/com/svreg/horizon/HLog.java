package com.svreg.horizon;

import org.slf4j.helpers.FormattingTuple;
import org.slf4j.helpers.MessageFormatter;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The mod's log lines, behind the "Log" switch (/horizon log on|off, the menu, config "log").
 * ON: everything, problems with their full stack trace. OFF (default): the routine lines (loaded, map ready, map
 * for world ...) are not written at all, and a problem is written only the first time it happens, as one short line
 * without a stack trace -- so the log stays quiet, but a real breakage still leaves one clue behind.
 */
final class HLog {
	private static final Set<String> SEEN = ConcurrentHashMap.newKeySet();

	private HLog() {
	}

	static void info(String fmt, Object... args) {
		if (HorizonConfig.log) {
			SvregHorizon.LOG.info(fmt, args);
		}
	}

	static void warn(String fmt, Object... args) {
		problem(false, fmt, args);
	}

	static void error(String fmt, Object... args) {
		problem(true, fmt, args);
	}

	private static void problem(boolean error, String fmt, Object... args) {
		if (HorizonConfig.log) {
			if (error) {
				SvregHorizon.LOG.error(fmt, args);
			} else {
				SvregHorizon.LOG.warn(fmt, args);
			}
			return;
		}
		if (!SEEN.add(fmt)) {
			return; // this kind of problem was already noted once
		}
		FormattingTuple ft = MessageFormatter.arrayFormat(fmt, args);
		Throwable t = ft.getThrowable();
		SvregHorizon.LOG.warn("{}{} (cuma ditulis sekali; detail lengkap: /horizon log on)",
				ft.getMessage(), t != null ? ": " + t : "");
	}
}
