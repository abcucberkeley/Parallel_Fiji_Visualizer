// Beside's group "other": the sums of the current image's pixels as ImageJ2's dataset and as ImgLib2 sees them
#@ ImagePlus imp
#@ ConvertService cs
import net.imglib2.img.display.imagej.ImageJFunctions
import net.imagej.Dataset
def sum(it) { double s = 0; long n = 0; for (v in it) { double d = v.getRealDouble(); if (!Double.isNaN(d)) s += d * (1 + n % 97); n++ }; return n + ":" + s }
def r
try {
  def d = cs.convert(imp, Dataset.class)
  r = "dataset " + sum(d) + " wrap " + sum(ImageJFunctions.wrapReal(imp))
} catch (Throwable t) { r = "failed " + t }
System.setProperty("pfv.desktop.script", r.toString())
