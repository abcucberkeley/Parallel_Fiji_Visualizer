package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;

import org.junit.Test;

import ij.util.StringSorter;

/** Channel and time point detection from file names (no natives needed). */
public class SeriesLayoutTest {

	private static String scan(int iter, String cam, String nm, String tile) {
		return "Scan_Iter_" + String.format("%04d", iter) + "_" + cam + "_ch0_CAM1_stack0000_" + nm
			+ "_0000000msec_0106060251msecAbs_" + tile + "_0000t.tif";
	}

	@Test
	public void microscopeNamesFormChannelsByTimePoints() {
		String[] names = {
			scan(1, "CamB", "560nm", "000x_003y_000z"), scan(0, "CamA", "488nm", "000x_003y_000z"),
			scan(2, "CamA", "488nm", "000x_003y_000z"), scan(1, "CamA", "488nm", "000x_003y_000z"),
			scan(0, "CamB", "560nm", "000x_003y_000z"), scan(2, "CamB", "560nm", "000x_003y_000z") };
		SeriesLayout l = SeriesLayout.detect(names);
		assertNotNull(l);
		assertEquals(2, l.channels);
		assertEquals(3, l.frames);
		assertArrayEquals(new String[] { "CamA_ch0_488nm", "CamB_ch0_560nm" }, l.channelNames);
		assertArrayEquals(new String[] { names[1], names[4], names[3], names[0], names[2], names[5] }, l.order);
	}

	@Test
	public void genericTokensWork() {
		SeriesLayout l = SeriesLayout.detect(new String[] { "img_c2_t1.tif", "img_c1_t2.tif", "img_c1_t1.tif", "img_c2_t2.tif" });
		assertNotNull(l);
		assertEquals(2, l.channels);
		assertEquals(2, l.frames);
		assertArrayEquals(new String[] { "img_c1_t1.tif", "img_c2_t1.tif", "img_c1_t2.tif", "img_c2_t2.tif" }, l.order);
	}

	@Test
	public void timePointsOnly() {
		SeriesLayout l = SeriesLayout.detect(new String[] { scan(2, "CamA", "488nm", "000x_000y_000z"),
			scan(0, "CamA", "488nm", "000x_000y_000z"), scan(1, "CamA", "488nm", "000x_000y_000z") });
		assertNotNull(l);
		assertEquals(1, l.channels);
		assertEquals(3, l.frames);
		assertEquals(scan(0, "CamA", "488nm", "000x_000y_000z"), l.order[0]);
	}

	@Test
	public void incompleteGridIsNotAHyperstack() {
		assertNull(SeriesLayout.detect(new String[] { scan(0, "CamA", "488nm", "000x_000y_000z"),
			scan(0, "CamB", "560nm", "000x_000y_000z"), scan(1, "CamA", "488nm", "000x_000y_000z") }));
	}

	@Test
	public void tilesAloneAreNotAHyperstack() {
		assertNull(SeriesLayout.detect(new String[] { scan(0, "CamA", "488nm", "000x_000y_000z"),
			scan(0, "CamA", "488nm", "001x_000y_000z") }));
	}

	/** The PetaKit5D DSR naming: time point in the second Iter number and the t suffix, four tiles per camera. */
	private static String dsr(int t, String cam, int tileY, long msecAbs) {
		return String.format("Scan_Iter_0000_%04d_%s_ch0_CAM1_stack0000_488nm_0000000msec_%010dmsecAbs_000x_%03dy_000z_%04dt.tif",
			t, cam, msecAbs, tileY, t);
	}

	@Test
	public void tilesAreStackedAlongZ() {
		String[] names = {
			dsr(0, "CamA", 3, 106060251L), dsr(0, "CamA", 2, 106082240L), dsr(0, "CamA", 1, 106104333L), dsr(0, "CamA", 0, 106126432L),
			dsr(0, "CamB", 3, 106060251L), dsr(0, "CamB", 2, 106082240L), dsr(0, "CamB", 1, 106104333L), dsr(0, "CamB", 0, 106126432L),
			dsr(1, "CamA", 3, 106148492L), dsr(1, "CamA", 2, 106170570L), dsr(1, "CamA", 1, 106192817L), dsr(1, "CamA", 0, 106215043L),
			dsr(1, "CamB", 3, 106148492L), dsr(1, "CamB", 2, 106170570L), dsr(1, "CamB", 1, 106192817L), dsr(1, "CamB", 0, 106215043L) };
		SeriesLayout l = SeriesLayout.detect(names);
		assertNotNull(l);
		assertEquals(2, l.channels);
		assertEquals(2, l.frames);
		assertEquals(4, l.filesPerCell);
		assertArrayEquals(new String[] { "CamA_ch0_488nm", "CamB_ch0_488nm" }, l.channelNames);
		// time point 0: CamA tiles y0..y3, then CamB tiles y0..y3; then time point 1
		assertEquals(dsr(0, "CamA", 0, 106126432L), l.order[0]);
		assertEquals(dsr(0, "CamA", 3, 106060251L), l.order[3]);
		assertEquals(dsr(0, "CamB", 0, 106126432L), l.order[4]);
		assertEquals(dsr(1, "CamA", 0, 106215043L), l.order[8]);
		assertEquals(dsr(1, "CamB", 3, 106148492L), l.order[15]);
	}

	@Test
	public void plainNamesAreLeftAlone() {
		assertNull(SeriesLayout.detect(new String[] { "a.tif", "b.tif", "c.tif" }));
		assertNull(SeriesLayout.detect(new String[] { "only.tif" }));
	}
	@Test
	public void distinguishingNamesDropTheSharedTokens() {
		String[] labels = SeriesLayout.distinguishingNames(new String[] {
			dsr(0, "CamA", 3, 106060251L), dsr(0, "CamB", 0, 106126432L), dsr(1, "CamA", 3, 106148492L) });
		assertArrayEquals(new String[] { "0000_CamA_0106060251msecAbs_003y_0000t.tif",
			"0000_CamB_0106126432msecAbs_000y_0000t.tif", "0001_CamA_0106148492msecAbs_003y_0001t.tif" }, labels);
		assertArrayEquals(new String[] { "c1", "c2" }, // t1.tif is shared too
			SeriesLayout.distinguishingNames(new String[] { "img_c1_t1.tif", "img_c2_t1.tif" }));
		// nothing to drop, or different shapes: names stay as they are
		assertArrayEquals(new String[] { "a.tif", "b.tif" }, SeriesLayout.distinguishingNames(new String[] { "a.tif", "b.tif" }));
		assertArrayEquals(new String[] { "a_b.tif", "a.tif" }, SeriesLayout.distinguishingNames(new String[] { "a_b.tif", "a.tif" }));
		assertArrayEquals(new String[] { "same.tif" }, SeriesLayout.distinguishingNames(new String[] { "same.tif" }));
	}

	/** What a layout is, or what detecting it threw, on one line per part. */
	private static String describe(String[] names, boolean before) {
		try {
			if (before) {
				SeriesLayoutBefore l = SeriesLayoutBefore.detect(names.clone());
				return l == null ? "none" : l.channels + " x " + l.frames + " x " + l.filesPerCell + "\n" + Arrays.toString(l.channelNames) + "\n" + String.join("\n", l.order);
			}
			SeriesLayout l = SeriesLayout.detect(names.clone());
			return l == null ? "none" : l.channels + " x " + l.frames + " x " + l.filesPerCell + "\n" + Arrays.toString(l.channelNames) + "\n" + String.join("\n", l.order);
		}
		catch (RuntimeException e) {
			return "threw " + e;
		}
	}

	private static String pick(Random r, String... of) {
		return of[r.nextInt(of.length)];
	}

	/** A number as names have them: plain, padded, or longer than the 12 (or the 19 a long takes) digits. */
	private static String number(Random r, int n) {
		switch (r.nextInt(12)) {
			case 0: return String.format(Locale.ROOT, "%02d", n);
			case 1: return String.format(Locale.ROOT, "%04d", n);
			case 2: return String.format(Locale.ROOT, "%014d", n);
			case 3: return (1 + r.nextInt(9)) + String.format(Locale.ROOT, "%012d", n);
			case 4: return r.nextInt(4) > 0 ? "" + n : (1 + r.nextInt(9)) + String.format(Locale.ROOT, "%021d", n);
			default: return "" + n;
		}
	}

	/** Names of one style: a grid of channels, time points and tiles, some with files missing, doubled or odd. */
	private static String[] randomNames(Random r) {
		int nC = 1 + r.nextInt(6), nT = 1 + r.nextInt(12), nTiles = r.nextInt(4) == 0 ? 1 + r.nextInt(40) : 1;
		String channel = pick(r, "", "Cam", "ch", "nm", "c", "all"), time = pick(r, "", "Iter", "Iter2", "t", "_t");
		String tile = pick(r, "", "tile", "plain", "word"), odd = pick(r, "", "\u0663", "\u00fc\u65e5", "\uD83D\uDD2C", "$1\\");
		boolean mixedNumbers = r.nextInt(3) == 0;
		List<String> names = new ArrayList<String>();
		for (int t = 0; t < nT; t++)
			for (int c = 0; c < nC; c++)
				for (int k = 0; k < nTiles; k++) {
					String n = "s" + odd, ct = mixedNumbers ? number(r, c) : "" + c, tt = mixedNumbers ? number(r, t) : String.format(Locale.ROOT, "%03d", t);
					String kk = mixedNumbers ? number(r, k) : "" + k;
					if (time.equals("Iter")) n += "_Iter_" + tt;
					if (time.equals("Iter2")) n += "_Iter_0000_" + tt;
					if (channel.equals("Cam") || channel.equals("all")) n += "_Cam" + (char) ('A' + c % 26);
					if (channel.equals("ch") || channel.equals("all")) n += "_ch" + ct;
					if (channel.equals("nm") || channel.equals("all")) n += "_" + (mixedNumbers ? ct : 400 + 10 * c) + "nm";
					if (channel.equals("c")) n += "_c" + ct;
					if (tile.equals("tile") && (!mixedNumbers || r.nextInt(8) > 0)) n += "_" + number(r, k % 3) + "x_" + kk + "y_" + (k / 3) + "z";
					if (tile.equals("plain")) n += "_" + kk;
					if (tile.equals("word")) n += "_" + pick(r, "a", "B", "b7", "b", "_", "\u0661", "7b") + k;
					if (time.equals("t")) n += "_t" + tt;
					if (time.equals("_t")) n += "_" + tt + "t";
					names.add(n + pick(r, ".tif", ".tif", ".tif", ".TIF"));
				}
		if (r.nextInt(4) == 0) names.remove(r.nextInt(names.size()));
		if (r.nextInt(6) == 0) names.add("notes" + r.nextInt(3) + ".tif");
		if (r.nextInt(8) == 0 && !names.isEmpty()) names.add(names.get(r.nextInt(names.size())));
		if (r.nextInt(3) > 0) Collections.shuffle(names, r);
		return names.toArray(new String[0]);
	}

	/**
	 * Over many random folders, the layout (and its error, for tile numbers no
	 * long holds) is what 1.6.4 finds, also where numbers are written with
	 * other digits.
	 */
	@Test
	public void layoutsAreThoseOfTheOldAlgorithm() {
		Locale before = Locale.getDefault();
		int[] found = new int[3];
		try {
			for (String locale : new String[] { "en-US", "ar-EG-u-nu-arab", "hi-IN-u-nu-deva" }) {
				Locale.setDefault(Locale.forLanguageTag(locale));
				for (int seed = 0; seed < 800; seed++) {
					String[] names = randomNames(new Random(seed));
					String old = describe(names, true);
					found[old.equals("none") ? 0 : old.startsWith("threw") ? 1 : 2]++;
					assertEquals(locale + ", seed " + seed + ": " + Arrays.toString(names), old, describe(names, false));
				}
			}
		}
		finally {
			Locale.setDefault(before);
		}
		assertTrue("layouts, errors and none were all tried: " + Arrays.toString(found), found[0] > 300 && found[1] > 20 && found[2] > 300);
	}

	/** What names are made of below: every token the rules know, what nearly is one, and what other alphabets have. */
	private static final String[] PIECES = { "Cam", "CamA", "CamB", "CamAb", "cam", "C", "c", "ch", "Ch", "xch", "nm", "nmx", "NM", "t", "T", "at", "Iter_", "iter_", "Iter",
		"_", "_", "_", "__", ".", "-", " ", "x_", "y_", "z", "a", "B", "b", "Z", "[", "tif", ".tif", "stack", "\n", "\r", "\r\n", "\u0085", "\u2028", "\u0000",
		"\u0663", "\u0661\u0662", "\uFF11", "\u00e9", "\u00c9", "\u00df", "\u0130", "\u0131", "\u212A", "k", "\u03c3", "\u03c2", "\u65e5", "\uD83D\uDD2C",
		"\uD801\uDC00", "\uD801\uDC28", "\uD801" };
	private static final String[] TOKENS = { "_Iter_#", "_Iter_#_#", "_CamA", "_CamB", "_ch#", "_#nm", "_c#", "_C#", "_t#", "_T#", "_#t", "_#x_#y_#z", "_#", "#", "_stack#", "_", "" };

	private static String filled(Random r, String token) {
		StringBuilder b = new StringBuilder();
		for (char c : token.toCharArray()) {
			if (c == '#') b.append(number(r, r.nextInt(r.nextBoolean() ? 3 : 120)));
			else b.append(c);
		}
		return b.toString();
	}

	private static String piece(Random r, boolean ascii) {
		String p = r.nextInt(3) == 0 ? number(r, r.nextInt(30)) : r.nextInt(3) == 0 ? filled(r, pick(r, TOKENS)) : pick(r, PIECES);
		return ascii && !p.chars().allMatch(c -> c < 128) ? "_" : p;
	}

	/** Names of one make, some of whose parts differ from name to name; or of anything at all, empty ones included. */
	private static String[] anyNames(Random r) {
		int parts = r.nextInt(9);
		boolean ascii = r.nextInt(3) > 0;
		String[] shared = new String[parts];
		for (int k = 0; k < parts; k++) shared[k] = r.nextInt(3) == 0 ? null : piece(r, ascii);
		String token = pick(r, TOKENS), end = pick(r, "", ".tif", ".tif", "_", "__", "_a.TIF", "\n", "\r\n", "\n\r", "\u2028");
		boolean wild = r.nextInt(4) == 0;
		String[] names = new String[r.nextInt(12) == 0 ? r.nextInt(3) : 2 + r.nextInt(r.nextInt(20) == 0 ? 300 : 25)];
		for (int i = 0; i < names.length; i++) {
			StringBuilder b = new StringBuilder();
			for (int k = wild ? r.nextInt(parts + 1) : 0; k < parts; k++) b.append(shared[k] != null && !wild ? shared[k] : piece(r, ascii));
			names[i] = b + filled(r, token) + end;
			int other = i == 0 ? 0 : r.nextInt(12);
			if (other == 1) names[i] = names[r.nextInt(i)];
			if (other == 2) names[i] = names[r.nextInt(i)].toUpperCase(Locale.ROOT);
			if (other == 3) names[i] = names[r.nextInt(i)].toLowerCase(Locale.ROOT);
			if (other == 4 && r.nextInt(4) == 0) names[i] = pick(r, "", "_", "__");
			names[i] = new String(names[i]); // (an object of its own: equal names are told apart below)
		}
		return names;
	}

	private static void assertSameObjects(String what, String[] expected, String[] found) {
		assertArrayEquals(what, expected, found);
		for (int i = 0; i < expected.length; i++) assertTrue(what + ": another of the equal names at " + i, expected[i] == found[i]);
	}

	/** Every token, key, order and label is what 1.6.4's expressions and ImageJ's sorter give, over names of many shapes. */
	@Test
	public void anyNamesAreReadAsBefore() {
		Locale before = Locale.getDefault();
		int channels = 0, times = 0, moved = 0, equal = 0, cut = 0, layouts = 0;
		try {
			for (int seed = 0; seed < 3000; seed++) {
				Locale.setDefault(Locale.forLanguageTag(seed % 10 == 0 ? "ar-EG-u-nu-arab" : seed % 10 == 1 ? "tr-TR" : "en-US"));
				String[] names = anyNames(new Random(seed)), given = names.clone();
				String at = "seed " + seed + ": " + Arrays.toString(names);
				char zero = SeriesLayout.zeroDigit();
				for (String n : names) {
					String channel = SeriesLayoutBefore.channelKey(n), time = SeriesLayoutBefore.timeKey(n), token = SeriesLayout.timeToken(n);
					assertEquals(at, channel, SeriesLayout.channelKey(n));
					assertEquals(at, time, token == null ? null : SeriesLayout.naturalKey(token, zero));
					if (!channel.isEmpty()) channels++;
					if (time != null) times++;
				}
				String[] sorted = StringSorter.sortNumerically(names.clone());
				assertSameObjects(at, sorted, SeriesLayout.sortNumerically(names));
				if (!Arrays.equals(sorted, names)) moved++;
				for (int i = 1; i < sorted.length; i++) if (!sorted[i].equals(sorted[i - 1]) && sorted[i].equalsIgnoreCase(sorted[i - 1])) equal++;
				String[] labels = SeriesLayoutBefore.distinguishingNames(names);
				assertArrayEquals(at, labels, SeriesLayout.distinguishingNames(names));
				if (!Arrays.equals(labels, names)) cut++;
				String layout = describe(names, true);
				assertEquals(at, layout, describe(names, false));
				if (!layout.equals("none") && !layout.startsWith("threw")) layouts++;
				assertSameObjects(at, given, names); // left as they were
			}
		}
		finally {
			Locale.setDefault(before);
		}
		String tried = channels + " channels, " + times + " times, " + moved + " sorted, " + equal + " alike but for case, " + cut + " labels cut, " + layouts + " layouts";
		assertTrue(tried, channels > 10000 && times > 10000 && moved > 1500 && equal > 3000 && cut > 300 && layouts > 60);
	}

	/**
	 * The keys names are sorted by are made once per name, not for every
	 * comparison, and without regular expressions: 1.6.4 allocated 23 KB per
	 * name here, 1.7.0 3.5, now 0.6.
	 */
	@Test
	public void namesAreTakenApartOnce() {
		String[] names = new String[4000];
		for (int i = 0; i < names.length; i++) names[i] = scan(i, "CamA", "488nm", "000x_000y_000z");
		Collections.shuffle(Arrays.asList(names), new Random(1));
		SeriesLayout.detect(names.clone()); // classes loaded
		com.sun.management.ThreadMXBean threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
		long me = Thread.currentThread().getId(), start = threads.getThreadAllocatedBytes(me);
		SeriesLayout l = SeriesLayout.detect(names);
		long perName = (threads.getThreadAllocatedBytes(me) - start) / names.length;
		assertEquals(names.length, l.frames);
		assertTrue(perName + " bytes allocated per name", perName < 1800);
	}
}
