package edu.abc.berkeley;

/** A step that could not be tried, and why: neither right nor wrong, and shown as such in the table. */
final class Skipped extends Exception {
	private static final long serialVersionUID = 1;

	Skipped(String why) { super(why); }
}
