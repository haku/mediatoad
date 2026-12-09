package mediatoad.util;

import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Paint;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.TexturePaint;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Iterator;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.FileImageOutputStream;
import javax.imageio.stream.ImageInputStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.twelvemonkeys.contrib.exif.EXIFUtilities;
import com.twelvemonkeys.contrib.exif.Orientation;
import com.twelvemonkeys.contrib.tiff.TIFFUtilities;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.prometheus.metrics.core.datapoints.Timer;
import io.prometheus.metrics.core.metrics.Histogram;
import io.prometheus.metrics.model.snapshots.Unit;

public class ImageResizer {

	private static final Histogram RESIZE_DURATION = Histogram.builder()
			.name("image_resize_duration")
			.unit(Unit.SECONDS)
			.help("Duraction of image resize operations.")
			.register();

	private static final Logger LOG = LoggerFactory.getLogger(ImageResizer.class);

	public ImageResizer() {
		LOG.info("Supported formats: {}", Arrays.toString(ImageIO.getReaderFileSuffixes()));
	}

	/**
	 * @param quality Max 1.0.
	 */
	public void scaleImageToFile (final File inF, final int size, final float quality, final File outF) throws IOException {
		try (final Timer timer = RESIZE_DURATION.startTimer()) {
			doScaleImageToFile(inF, size, quality, outF);
		}
	}

	public void doScaleImageToFile (final File inF, final int size, final float quality, final File outF) throws IOException {
		if (size < 16 || size > 1000) throw new IllegalArgumentException("Invalid size: " + size);

		final BufferedImage inImg = readImage(inF);

		if (inImg.getWidth() < 1 || inImg.getHeight() < 1) throw new IllegalArgumentException("Image too small: " + inF.getAbsolutePath());

		final int width, height;
		if (inImg.getWidth() == inImg.getHeight()) {
			width = size;
			height = size;
		}
		else if (inImg.getWidth() > inImg.getHeight()) {
			width = size;
			height = (int) (inImg.getHeight() * size / (double) inImg.getWidth());
		}
		else {
			width = (int) (inImg.getWidth() * size / (double) inImg.getHeight());
			height = size;
		}

		final BufferedImage outImg = scaleImage(inImg, width, height);
		writeImageViaTmpFile(outImg, quality, outF);
	}

	private static BufferedImage readImage(final File file) throws IOException {
		try (ImageInputStream input = ImageIO.createImageInputStream(file)) {
			final Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
			if (!readers.hasNext()) {
				throw new IOException("No reader for: " + file);
			}

			Exception lastException = null;
			while (readers.hasNext()) {
				final ImageReader reader = readers.next();
				try {
					input.mark();
					reader.setInput(input, true, false);

					final ImageReadParam param = reader.getDefaultReadParam();
					final BufferedImage image = reader.read(0, param);

					final Orientation orientation = EXIFUtilities.findImageOrientation(reader.getImageMetadata(0));
					return TIFFUtilities.applyOrientation(image, orientation.value());
				}
				catch (final Exception e) {
					input.reset();
					lastException = e;
				}
				finally {
					reader.dispose();
				}
			}
			if (lastException != null) {
				LOG.warn("Failed to decode \"{}\": {}", file.getAbsolutePath(), ExceptionHelper.causeTrace(lastException));
				if (lastException instanceof IOException) throw (IOException) lastException;
				throw new IOException(lastException);
			}
		}
		return null;
	}

	private static BufferedImage scaleImage (final BufferedImage inImg, final int width, final int height) {
		final BufferedImage outImg = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
		final Graphics2D g = outImg.createGraphics();
		try {
			g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
			g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

			// TODO only do this if mime type says it is needed?
			g.setPaint(createCheckerboardPaint(16));
			g.fillRect(0, 0, width, height);

			g.setComposite(AlphaComposite.SrcOver);
			g.drawImage(inImg, 0, 0, width, height, null);
		}
		finally {
			g.dispose();
		}
		return outImg;
	}

	private static Paint createCheckerboardPaint(final int size) {
		final BufferedImage pattern = new BufferedImage(size * 2, size * 2, BufferedImage.TYPE_INT_RGB);
		final Graphics2D g = pattern.createGraphics();
		try {
			g.setColor(Color.WHITE);
			g.fillRect(0, 0, size * 2, size * 2);

			g.setColor(new Color(192, 192, 192));
			g.fillRect(0, 0, size, size);
			g.fillRect(size, size, size, size);
		}
		finally {
			g.dispose();
		}
		return new TexturePaint(
				pattern,
				new Rectangle(0, 0, pattern.getWidth(), pattern.getHeight()));
	}

	@SuppressFBWarnings("PATH_TRAVERSAL_IN")
	private static void writeImageViaTmpFile (final BufferedImage outImg, final float quality, final File f) throws IOException {
		final File ftmp = new File(f.getAbsolutePath() + ".tmp");
		try {
			writeImageToFile(outImg, quality, ftmp);
			if (!ftmp.renameTo(f)) throw new IOException("Failed to rename '" + ftmp.getAbsolutePath() + "' to '" + f.getAbsolutePath() + "'.");
		}
		finally {
			if (ftmp.exists()) {
				if (!ftmp.delete()) throw new IOException("Failed to delete tmp file: " + ftmp.getAbsolutePath());
			}
		}
	}

	private static void writeImageToFile (final BufferedImage outImg, final float quality, final File f) throws IOException {
		final ImageWriter jpgWriter = ImageIO.getImageWritersByFormatName("jpg").next();
		try {
			final ImageWriteParam jpegParams = jpgWriter.getDefaultWriteParam();
			jpegParams.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
			jpegParams.setCompressionQuality(quality);

			final FileImageOutputStream ios = new FileImageOutputStream(f);
			try {
				jpgWriter.setOutput(ios);
				jpgWriter.write(null, new IIOImage(outImg, null, null), jpegParams);
			}
			finally {
				ios.close();
			}
		}
		finally {
			jpgWriter.dispose();
		}
	}

}
