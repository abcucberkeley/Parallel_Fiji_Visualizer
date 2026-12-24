package edu.abc.berkeley;

/** Something came out otherwise than it should. */
class Wrong extends Exception {
	private static final long serialVersionUID = 1;

	final String expected, found;

	Wrong(String expected, String found) {
		super("expected " + expected + "; found " + found);
		this.expected = expected;
		this.found = found;
	}
}
