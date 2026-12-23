package edu.abc.berkeley;

import java.text.DecimalFormatSymbols;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Works out the channels and time points of a folder of files from their
 * names, so the sequence can open as a hyperstack with channel and frame
 * sliders. A channel is identified by the tokens {@code Cam<X>}, {@code ch<n>}
 * and {@code <nnn>nm} of the lab's microscope names (any combination of them
 * that differs between files), or by a generic {@code c<n>} token; a time
 * point by the numbers after {@code Iter_} (e.g. {@code Iter_0000_0001}), the
 * {@code _0001t} suffix, or a generic {@code t<n>}. Files that share a channel
 * and time point but differ otherwise (tiles) are stacked along z, in tile
 * order. Detection succeeds only when every channel has the same time points
 * and every channel/time point cell holds the same number of files.
 * <p>
 * The names are looked through by hand, not with regular expressions: those
 * took most of the time a folder of 10,000 files spent on its names. Each
 * method gives the expression it stands for.
 */
public final class SeriesLayout {

	/** The digits a number counts by in natural order: its last 12, padded with zeros. */
	private static final int KEY_DIGITS = 12;

	public final int channels;
	public final int frames;
	/** Files per channel/time point cell (tiles); they are stacked along z. */
	public final int filesPerCell;
	/** One label per channel, e.g. "CamA_ch0_488nm", in channel order. */
	public final String[] channelNames;
	/** The file names in opening order: time point outer, channel inner, then tile. */
	public final String[] order;

	private SeriesLayout(String[] channelNames, int frames, int filesPerCell, String[] order) {
		this.channels = channelNames.length;
		this.frames = frames;
		this.filesPerCell = filesPerCell;
		this.channelNames = channelNames;
		this.order = order;
	}

	/** The layout of these files, or null if they do not describe channels or time points. */
	public static SeriesLayout detect(String[] names) {
		if (names == null || names.length < 2) return null;
		final int n = names.length;
		// Channels and times are numbered as they first appear
		Map<String, Integer> channelAt = new LinkedHashMap<String, Integer>(), timeAt = new LinkedHashMap<String, Integer>();
		int[] chan = new int[n];
		String[] time = new String[n];
		int withTime = 0;
		for (int i = 0; i < n; i++) {
			chan[i] = indexOf(channelKey(names[i]), channelAt);
			time[i] = timeToken(names[i]);
			if (time[i] != null) withTime++;
		}
		if (withTime != 0 && withTime != n) return null; // some files dated, some not
		final int nC = channelAt.size();
		if (nC == 1 && withTime == 0) return null;

		final char zero = zeroDigit();
		int[] cell = new int[n];
		for (int i = 0; i < n && withTime > 0; i++) cell[i] = indexOf(naturalKey(time[i], zero), timeAt);
		final int nT = Math.max(1, timeAt.size());
		if (nC == 1 && nT == 1) return null;
		if ((long) nC * nT > n) return null; // a channel is missing a time point
		SortKey[] channelList = sortKeys(channelAt.keySet().toArray(new String[0]), 0, nC, false, zero);
		String[] timeList = timeAt.keySet().toArray(new String[0]); // (natural keys already)
		Arrays.sort(timeList);
		int[] channelRank = new int[nC], timeRank = new int[nT];
		String[] channelNames = new String[nC];
		for (int c = 0; c < nC; c++) {
			channelNames[c] = channelList[c].name;
			channelRank[channelAt.get(channelNames[c])] = c;
		}
		for (int t = 0; t < timeList.length; t++) timeRank[timeAt.get(timeList[t])] = t;

		// Were a cell short of files, another would have too many
		final int perCell = n / (nC * nT);
		int[] held = new int[nC * nT];
		String[] order = new String[n];
		for (int i = 0; i < n; i++) {
			int at = timeRank[cell[i]] * nC + channelRank[chan[i]];
			if (held[at] == perCell) return null; // uneven cells
			order[at * perCell + held[at]++] = names[i];
		}
		if (perCell > 1)
			for (int from = 0; from < n; from += perCell) {
				SortKey[] files = sortKeys(order, from, from + perCell, true, zero);
				for (int k = 0; k < perCell; k++) order[from + k] = files[k].name;
			}
		return new SeriesLayout(channelNames, nT, perCell, order);
	}

	/** The number of a key: its place among the keys met so far, to which it is added when new. */
	private static int indexOf(String key, Map<String, Integer> keys) {
		Integer at = keys.get(key);
		if (at == null) keys.put(key, at = keys.size());
		return at;
	}

	/**
	 * The names sorted as ImageJ's StringSorter.sortNumerically sorts them: the
	 * first number of each name padded with zeros to the longest first number,
	 * the second to the longest second one and so on, upper and lower case
	 * alike, names that compare equal in their order.
	 */
	public static String[] sortNumerically(String[] names) {
		int[] widest = new int[8];
		int longest = 0;
		boolean ascii = true;
		for (String s : names) {
			int n = s.length();
			longest = Math.max(longest, n);
			for (int i = 0, number = 0; i < n;) {
				char c = s.charAt(i);
				if (!isDigit(c)) {
					if (c >= 128) ascii = false;
					i++;
					continue;
				}
				int end = digitsEnd(s, i);
				if (number == widest.length) widest = Arrays.copyOf(widest, 2 * number);
				widest[number] = Math.max(widest[number], end - i);
				number++;
				i = end;
			}
		}
		// Lower case once here rather than at every comparison. Beyond ASCII,
		// what is alike differs between Java versions: String compares.
		final boolean lower = ascii;
		NameKey[] keys = new NameKey[names.length];
		char[] key = new char[longest + 16];
		for (int f = 0; f < names.length; f++) {
			String s = names[f];
			int n = s.length(), k = 0;
			for (int i = 0, number = 0; i < n;) {
				char c = s.charAt(i);
				int end = i + 1, pad = 0;
				if (isDigit(c)) {
					end = digitsEnd(s, i);
					pad = widest[number++] - (end - i);
				}
				else if (lower && c >= 'A' && c <= 'Z') c += 'a' - 'A';
				if (k + pad + end - i > key.length) key = Arrays.copyOf(key, 2 * (k + pad + end - i));
				while (pad-- > 0) key[k++] = '0';
				key[k++] = c;
				while (++i < end) key[k++] = s.charAt(i);
			}
			keys[f] = new NameKey(new String(key, 0, k), s, lower);
		}
		Arrays.sort(keys);
		String[] sorted = new String[names.length];
		for (int f = 0; f < sorted.length; f++) sorted[f] = keys[f].name;
		return sorted;
	}

	/** A name and what sortNumerically compares of it (not with a lambda: a new Java 8 takes 20 ms for its first). */
	private static final class NameKey implements Comparable<NameKey> {
		final String key, name;
		/** Whether the key is in lower case already. */
		private final boolean lower;

		NameKey(String key, String name, boolean lower) {
			this.key = key;
			this.name = name;
			this.lower = lower;
		}

		@Override
		public int compareTo(NameKey o) {
			return lower ? key.compareTo(o.key) : key.compareToIgnoreCase(o.key);
		}
	}

	/**
	 * Short labels for a set of file names: the tokens (split at "_") that are
	 * identical in every name are dropped, leaving what tells the files apart,
	 * e.g. the camera, time point and tile of a microscope name. ImageJ shows
	 * at most 60 characters of a slice label, and the full names are longer
	 * than that with their distinguishing part at the end. Names that do not
	 * all have the same number of tokens are returned unchanged.
	 */
	public static String[] distinguishingNames(String[] names) {
		String[] out = names.clone();
		if (names.length < 2) return out;
		String[] first = names[0].split("_");
		boolean[] keep = new boolean[first.length];
		for (int i = 1; i < names.length; i++) {
			String s = names[i];
			int end = tokensEnd(s), k = 0;
			if (end == 0 && !s.isEmpty()) return out; // no token at all
			for (int from = 0; from <= end; k++) {
				int to = tokenEnd(s, from, end);
				if (k == keep.length) return out;
				if (!keep[k]) keep[k] = to - from != first[k].length() || !s.startsWith(first[k], from);
				from = to + 1;
			}
			if (k != keep.length) return out;
		}
		boolean none = true;
		for (boolean k : keep) none &= !k;
		if (none) return out;
		char[] label = new char[0];
		for (int i = 0; i < names.length; i++) {
			String s = names[i];
			if (label.length < s.length()) label = new char[s.length()];
			int end = tokensEnd(s), n = 0;
			for (int from = 0, k = 0; from <= end; k++) {
				int to = tokenEnd(s, from, end);
				if (keep[k]) {
					if (n > 0) label[n++] = '_';
					s.getChars(from, to, label, n);
					n += to - from;
				}
				from = to + 1;
			}
			out[i] = new String(label, 0, n);
		}
		return out;
	}

	/** Where the last token of split("_") ends: it leaves out empty ones at the end. */
	private static int tokensEnd(String s) {
		int end = s.length();
		while (end > 0 && s.charAt(end - 1) == '_') end--;
		return end;
	}

	private static int tokenEnd(String s, int from, int end) {
		int to = s.indexOf('_', from);
		return to < 0 || to > end ? end : to;
	}

	/** The channel tokens of a name joined with "_", or "" when it has none. */
	static String channelKey(String name) {
		String one = "";
		StringBuilder more = null;
		for (int i = 0, n = name.length(); i < n;) {
			int end = channelEnd(name, i);
			if (end < 0) {
				i++;
				continue;
			}
			String token = name.substring(i, end);
			if (one.isEmpty()) one = token;
			else (more == null ? more = new StringBuilder(one) : more).append('_').append(token);
			i = end;
		}
		return more == null ? one : more.toString();
	}

	/**
	 * Where the channel token that begins at i ends, or -1 if none does:
	 * <pre>
	 * Cam[A-Z](?![A-Za-z])
	 * (?&lt;![A-Za-z])ch\d+
	 * (?&lt;![A-Za-z0-9])\d+nm(?![A-Za-z])
	 * (?&lt;![A-Za-z0-9])[cC]\d+(?![A-Za-z0-9])
	 * </pre>
	 */
	private static int channelEnd(String s, int i) {
		char c = s.charAt(i);
		if (c != 'c' && c != 'C' && !isDigit(c)) return -1;
		if (c == 'C' && s.startsWith("am", i + 1)) {
			char cam = at(s, i + 3);
			return cam >= 'A' && cam <= 'Z' && !isLetter(at(s, i + 4)) ? i + 4 : -1;
		}
		char before = at(s, i - 1);
		if (isLetter(before)) return -1;
		if (c == 'c' && at(s, i + 1) == 'h') {
			int end = digitsEnd(s, i + 2);
			return end > i + 2 ? end : -1;
		}
		if (isDigit(before)) return -1;
		int end = digitsEnd(s, i + 1);
		if (isDigit(c)) return s.startsWith("nm", end) && !isLetter(at(s, end + 2)) ? end + 2 : -1;
		return end > i + 1 && !isLetter(at(s, end)) ? end : -1;
	}

	/**
	 * The time point in a name, or null when it has none: group 1 of the first
	 * of these that is found.
	 * <pre>
	 * Iter_(\d+(?:_\d+)*)
	 * _(\d+)t(?=\.|_|$)
	 * (?&lt;![A-Za-z0-9])[tT](\d+)(?![A-Za-z0-9])
	 * </pre>
	 */
	static String timeToken(String name) {
		for (int i = name.indexOf("Iter_"); i >= 0; i = name.indexOf("Iter_", i + 1)) {
			int from = i + 5, end = digitsEnd(name, from);
			if (end == from) continue;
			while (at(name, end) == '_' && isDigit(at(name, end + 1))) end = digitsEnd(name, end + 1);
			return name.substring(from, end);
		}
		for (int i = name.indexOf('_'); i >= 0; i = name.indexOf('_', i + 1)) {
			int end = digitsEnd(name, i + 1);
			if (end > i + 1 && at(name, end) == 't' && endsToken(name, end + 1)) return name.substring(i + 1, end);
		}
		for (int i = 0; i < name.length(); i++) {
			char c = name.charAt(i);
			if (c != 't' && c != 'T' || isLetter(at(name, i - 1)) || isDigit(at(name, i - 1))) continue;
			int end = digitsEnd(name, i + 1);
			if (end > i + 1 && !isLetter(at(name, end))) return name.substring(i + 1, end);
		}
		return null;
	}

	/** Whether (?=\.|_|$) holds at i; $ also does before a line end that ends the name. */
	private static boolean endsToken(String s, int i) {
		int left = s.length() - i;
		char c = at(s, i);
		return left == 0 || c == '.' || c == '_' || left == 1 && "\n\r\u0085\u2028\u2029".indexOf(c) >= 0
			|| left == 2 && c == '\r' && at(s, i + 1) == '\n';
	}

	/** The names from..to in natural order, or as the files of one cell (byTile). Names that compare equal keep their order. */
	private static SortKey[] sortKeys(String[] names, int from, int to, boolean byTile, char zero) {
		SortKey[] keys = new SortKey[to - from];
		for (int i = from; i < to; i++) keys[i - from] = new SortKey(names[i], byTile, zero);
		Arrays.sort(keys);
		return keys;
	}

	/**
	 * What a name is sorted by, made once per name rather than for every
	 * comparison. Natural order: digit runs compare numerically, so c2 sorts
	 * before c10. Files of one cell go by tile position (x, then y, then z)
	 * when both have one, else in natural order.
	 */
	private static final class SortKey implements Comparable<SortKey> {
		final String name;
		private final char zero;
		/** Made when first needed: tiles mostly do without. */
		private String natural;
		/** The tile's x, y and z as in the name, or null. */
		private final String[] tile;

		SortKey(String name, boolean byTile, char zero) {
			this.name = name;
			this.zero = zero;
			this.tile = byTile ? tile(name) : null;
		}

		@Override
		public int compareTo(SortKey o) {
			if (tile != null && o.tile != null) {
				for (int g = 0; g < 3; g++) {
					int d = Long.compare(Long.parseLong(tile[g]), Long.parseLong(o.tile[g]));
					if (d != 0) return d;
				}
			}
			return natural().compareTo(o.natural());
		}

		private String natural() {
			if (natural == null) natural = naturalKey(name, zero);
			return natural;
		}
	}

	/** The groups of the first (\d+)x_(\d+)y_(\d+)z in a name, or null. */
	private static String[] tile(String s) {
		for (int i = 0; i < s.length(); i++) {
			if (!isDigit(s.charAt(i))) continue;
			int x = digitsEnd(s, i);
			if (s.startsWith("x_", x)) {
				int y = digitsEnd(s, x + 2);
				if (y > x + 2 && s.startsWith("y_", y)) {
					int z = digitsEnd(s, y + 2);
					if (z > y + 2 && at(s, z) == 'z')
						return new String[] { s.substring(i, x), s.substring(x + 2, y), s.substring(y + 2, z) };
				}
			}
			i = x; // (no digit)
		}
		return null;
	}

	/**
	 * The name with every run of digits (0 to 9) cut to its last 12 and padded
	 * to them with zeros. The digits are written as String.format writes them
	 * in the user's language (Arabic ones, say), as they always were here: it
	 * decides whether a digit sorts before a letter.
	 */
	static String naturalKey(String s, char zero) {
		int n = s.length();
		StringBuilder out = new StringBuilder(n + 4 * KEY_DIGITS);
		for (int i = 0; i < n;) {
			char c = s.charAt(i);
			if (!isDigit(c)) {
				out.append(c);
				i++;
				continue;
			}
			int end = digitsEnd(s, i);
			int from = Math.max(i, end - KEY_DIGITS);
			for (int k = end - from; k < KEY_DIGITS; k++) out.append(zero);
			for (int k = from; k < end; k++) out.append((char) (s.charAt(k) - '0' + zero));
			i = end;
		}
		return out.toString();
	}

	/** The zero of the user's language, for naturalKey. */
	static char zeroDigit() {
		return DecimalFormatSymbols.getInstance(Locale.getDefault(Locale.Category.FORMAT)).getZeroDigit();
	}

	private static boolean isDigit(char c) {
		return c >= '0' && c <= '9';
	}

	private static boolean isLetter(char c) {
		return c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z';
	}

	/** The end of the digits that begin at i, i if there are none. */
	private static int digitsEnd(String s, int i) {
		while (i < s.length() && isDigit(s.charAt(i))) i++;
		return i;
	}

	/** The character at i, or one that is no letter, digit or sign when s has none there. */
	private static char at(String s, int i) {
		return i >= 0 && i < s.length() ? s.charAt(i) : 0;
	}
}
