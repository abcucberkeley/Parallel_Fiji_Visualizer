package edu.abc.berkeley;

import java.text.DecimalFormatSymbols;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
 */
public final class SeriesLayout {

	private static final Pattern CHANNEL = Pattern.compile(
		"Cam[A-Z](?![A-Za-z])|(?<![A-Za-z])ch\\d+|(?<![A-Za-z0-9])\\d+nm(?![A-Za-z])|(?<![A-Za-z0-9])[cC]\\d+(?![A-Za-z0-9])");
	private static final Pattern ITER = Pattern.compile("Iter_(\\d+(?:_\\d+)*)");
	private static final Pattern T_SUFFIX = Pattern.compile("_(\\d+)t(?=\\.|_|$)");
	private static final Pattern GENERIC_T = Pattern.compile("(?<![A-Za-z0-9])[tT](\\d+)(?![A-Za-z0-9])");
	private static final Pattern TILE = Pattern.compile("(\\d+)x_(\\d+)y_(\\d+)z");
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
		String[] chan = new String[names.length];
		String[] time = new String[names.length];
		int withTime = 0;
		for (int i = 0; i < names.length; i++) {
			chan[i] = channelKey(names[i]);
			time[i] = timeKey(names[i]);
			if (time[i] != null) withTime++;
			else time[i] = "";
		}
		if (withTime != 0 && withTime != names.length) return null; // some files dated, some not

		Set<String> channelSet = new LinkedHashSet<String>(), timeSet = new LinkedHashSet<String>();
		Map<String, List<String>> cells = new LinkedHashMap<String, List<String>>();
		for (int i = 0; i < names.length; i++) {
			channelSet.add(chan[i]);
			timeSet.add(time[i]);
			String cell = chan[i] + " " + time[i];
			List<String> files = cells.get(cell);
			if (files == null) cells.put(cell, files = new ArrayList<String>());
			files.add(names[i]);
		}
		final int nC = channelSet.size(), nT = timeSet.size();
		if (nC == 1 && nT == 1) return null;
		if (cells.size() != nC * nT) return null; // a channel is missing a time point
		final int perCell = names.length / cells.size();
		for (List<String> files : cells.values())
			if (files.size() != perCell) return null; // uneven cells

		List<String> channelList = sorted(channelSet, false), timeList = sorted(timeSet, false);
		String[] order = new String[names.length];
		int k = 0;
		for (String t : timeList)
			for (String c : channelList) {
				List<String> files = cells.get(c + " " + t);
				for (String f : perCell == 1 ? files : sorted(files, true)) order[k++] = f;
			}
		return new SeriesLayout(channelList.toArray(new String[0]), nT, perCell, order);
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
		String[][] tokens = new String[names.length][];
		for (int i = 0; i < names.length; i++) {
			tokens[i] = names[i].split("_");
			if (tokens[i].length != tokens[0].length) return out;
		}
		boolean[] keep = new boolean[tokens[0].length];
		int kept = 0;
		for (int k = 0; k < keep.length; k++) {
			for (int i = 1; i < names.length && !keep[k]; i++)
				if (!tokens[i][k].equals(tokens[0][k])) keep[k] = true;
			if (keep[k]) kept++;
		}
		if (kept == 0) return out;
		for (int i = 0; i < names.length; i++) {
			StringBuilder b = new StringBuilder();
			for (int k = 0; k < keep.length; k++) {
				if (!keep[k]) continue;
				if (b.length() > 0) b.append('_');
				b.append(tokens[i][k]);
			}
			out[i] = b.toString();
		}
		return out;
	}

	/** The channel tokens of a name joined with "_", or "" when it has none. */
	static String channelKey(String name) {
		StringBuilder key = new StringBuilder();
		Matcher m = CHANNEL.matcher(name);
		while (m.find()) {
			if (key.length() > 0) key.append('_');
			key.append(m.group());
		}
		return key.toString();
	}

	/** The time point of a name as a sortable key, or null when it has none. */
	static String timeKey(String name) {
		Matcher m = ITER.matcher(name);
		if (m.find()) return naturalKey(m.group(1));
		m = T_SUFFIX.matcher(name);
		if (m.find()) return naturalKey(m.group(1));
		m = GENERIC_T.matcher(name);
		if (m.find()) return naturalKey(m.group(1));
		return null;
	}

	/** The names in natural order, or as the files of one cell (byTile). Names that compare equal keep their order. */
	private static List<String> sorted(Iterable<String> names, boolean byTile) {
		List<SortKey> keys = new ArrayList<SortKey>();
		for (String n : names) keys.add(new SortKey(n, byTile));
		Collections.sort(keys);
		List<String> out = new ArrayList<String>(keys.size());
		for (SortKey k : keys) out.add(k.name);
		return out;
	}

	/**
	 * What a name is sorted by, made once per name rather than for every
	 * comparison. Natural order: digit runs compare numerically, so c2 sorts
	 * before c10. Files of one cell go by tile position (x, then y, then z)
	 * when both have one, else in natural order.
	 */
	private static final class SortKey implements Comparable<SortKey> {
		final String name;
		private final String natural;
		/** The tile's x, y and z as in the name, or null. */
		private final String[] tile;

		SortKey(String name, boolean byTile) {
			this.name = name;
			this.natural = naturalKey(name);
			Matcher m = byTile ? TILE.matcher(name) : null;
			this.tile = m != null && m.find() ? new String[] { m.group(1), m.group(2), m.group(3) } : null;
		}

		@Override
		public int compareTo(SortKey o) {
			if (tile != null && o.tile != null) {
				for (int g = 0; g < 3; g++) {
					int d = Long.compare(Long.parseLong(tile[g]), Long.parseLong(o.tile[g]));
					if (d != 0) return d;
				}
			}
			return natural.compareTo(o.natural);
		}
	}

	/**
	 * The name with every run of digits (0 to 9) cut to its last 12 and padded
	 * to them with zeros. The digits are written as String.format writes them
	 * in the user's language (Arabic ones, say), as they always were here: it
	 * decides whether a digit sorts before a letter.
	 */
	private static String naturalKey(String s) {
		int n = s.length();
		StringBuilder out = new StringBuilder(n + 4 * KEY_DIGITS);
		char zero = 0;
		for (int i = 0; i < n;) {
			char c = s.charAt(i);
			if (!isDigit(c)) {
				out.append(c);
				i++;
				continue;
			}
			if (zero == 0) zero = DecimalFormatSymbols.getInstance(Locale.getDefault(Locale.Category.FORMAT)).getZeroDigit();
			int end = i + 1;
			while (end < n && isDigit(s.charAt(end))) end++;
			int from = Math.max(i, end - KEY_DIGITS);
			for (int k = end - from; k < KEY_DIGITS; k++) out.append(zero);
			for (int k = from; k < end; k++) out.append((char) (s.charAt(k) - '0' + zero));
			i = end;
		}
		return out.toString();
	}

	private static boolean isDigit(char c) {
		return c >= '0' && c <= '9';
	}
}
