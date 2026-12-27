// Beside's group "lost": what a script and ImageJ2 get of a slice of the current image that cannot be read, or could not be a moment ago.
// The property pfv.desktop.way names the way; the answer is the first pixel's value, "ok" or "refused ...".
#@ ImagePlus imp
#@ ConvertService cs
#@ Context context
import ij.IJ
import net.imagej.Dataset
import net.imagej.display.ImageDisplay
import net.imagej.display.ImageDisplayService
import net.imglib2.img.display.imagej.ImageJFunctions
import org.scijava.ui.swing.script.TextEditor
def way = System.getProperty("pfv.desktop.way"), n = imp.currentSlice
def at = { it -> def r = it.randomAccess(); r.setPosition([0, 0, n - 1] as long[]); r.get().getRealDouble() }
def editor = { String name, String code ->
  System.clearProperty("pfv.desktop.editor")
  def e
  java.awt.EventQueue.invokeAndWait { e = new TextEditor(context); e.createNewDocument(name, code); e.visible = true }
  Thread.sleep(500) // (the document has its language a moment later)
  java.awt.EventQueue.invokeAndWait { e.runText() } // (as its Run button does: from another thread Java's windows can hang)
  for (int k = 0; k < 80 && System.getProperty("pfv.desktop.editor") == null; k++) Thread.sleep(100)
  java.awt.EventQueue.invokeAndWait { e.dispose() }
  System.getProperty("pfv.desktop.editor") ?: "refused, the editor's script did not get to its end"
}
def r, thread = Thread.currentThread().name
try {
  r = [
    "the processor": { imp.getProcessor().getf(0) },
    "the mean": { imp.statistics.mean },
    "a pixel": { imp.getPixel(0, 0)[0] },
    "a copy": { imp.crop().getProcessor().getf(0) },
    "ImageJ2's dataset": { at(cs.convert(imp, Dataset.class)) },
    "ImageJ2's display": { at(context.service(ImageDisplayService.class).getActiveDataset(cs.convert(imp, ImageDisplay.class))) },
    "ImgLib2's image": { at(ImageJFunctions.wrapReal(imp)) },
    "ImgLib2's image of the slice": { ImageJFunctions.wrapReal(new ij.ImagePlus("p", imp.getProcessor())).firstElement().getRealDouble() },
    "a script in the Script Editor": { editor("a.groovy", "#@ ImagePlus imp\nSystem.setProperty('pfv.desktop.editor', '' + imp.getProcessor().getf(0))") },
    "a macro in the Script Editor": { editor("b.ijm", "m = getValue('Mean'); call('java.lang.System.setProperty', 'pfv.desktop.editor', '' + m);") },
    "only the image's size": { imp.width + imp.stackSize; "ok" },
    "its picture": { imp.image; "ok" },
    "a lookup table": { IJ.run(imp, "Fire", ""); "ok" },
    "the display range": { imp.setDisplayRange(5, 5000); imp.updateAndDraw(); "ok" },
    "the Script Editor, for the size": { editor("c.groovy", "#@ ImagePlus imp\nSystem.setProperty('pfv.desktop.editor', imp.width > 0 ? 'ok' : '')") }
  ][way]()
} catch (Throwable t) { r = "refused, " + t }
Thread.currentThread().name = thread // (IJ.run leaves its command's, and whoever waits for commands to end would wait for the pool's idle thread)
System.setProperty("pfv.desktop.script", r.toString())
