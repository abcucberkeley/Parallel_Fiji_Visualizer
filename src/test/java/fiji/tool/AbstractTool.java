package fiji.tool;

import java.awt.event.MouseWheelEvent;
import java.awt.event.MouseWheelListener;

import ij.gui.ImageWindow;

/**
 * In place of the class of this name in Fiji (its library fiji-lib), which the
 * tests do not have: what a tool with a wheel of its own does to a window's
 * listeners, under the names that the plugin and such tools know them by. The
 * check in a real Fiji (src/test/desktop) has the real one.
 */
public abstract class AbstractTool {
	private AbstractTool() {
	}

	/** Does to a window what a tool does when it is started, or when an image is opened later: the tool's wheel first, then ImageJ's, of which it knows one listener, the last. */
	public static void start(ImageWindow window, MouseWheelListener tools) {
		window.addMouseWheelListener(new MouseWheelProxy(tools));
		MouseWheelListener imageJs = null;
		for (MouseWheelListener l : window.getMouseWheelListeners())
			if (l == window || l.getClass().getName().endsWith("MouseWheelProxyIfNotConsumed")) imageJs = l;
		window.removeMouseWheelListener(imageJs);
		window.addMouseWheelListener(imageJs == null || imageJs == window ? new MouseWheelProxyIfNotConsumed(window) : imageJs);
	}

	/** (The real one asks whether the tool is the one chosen in the toolbar.) */
	static final class MouseWheelProxy implements MouseWheelListener {
		private final MouseWheelListener tools;

		MouseWheelProxy(MouseWheelListener tools) {
			this.tools = tools;
		}

		@Override
		public void mouseWheelMoved(MouseWheelEvent e) {
			tools.mouseWheelMoved(e);
		}
	}

	static final class MouseWheelProxyIfNotConsumed implements MouseWheelListener {
		private final MouseWheelListener imageJs;

		MouseWheelProxyIfNotConsumed(MouseWheelListener imageJs) {
			this.imageJs = imageJs;
		}

		@Override
		public void mouseWheelMoved(MouseWheelEvent e) {
			if (!e.isConsumed()) imageJs.mouseWheelMoved(e);
		}
	}
}
