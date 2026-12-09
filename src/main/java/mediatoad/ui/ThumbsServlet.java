package mediatoad.ui;

import java.io.File;
import java.io.IOException;
import java.net.MalformedURLException;

import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.eclipse.jetty.util.resource.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import mediatoad.media.ContentItem;
import mediatoad.media.ContentTree;
import mediatoad.media.ThumbnailGenerator;
import mediatoad.util.MyFileServlet;

public class ThumbsServlet extends MyFileServlet {

	private static final Logger LOG = LoggerFactory.getLogger(ThumbsServlet.class);
	private static final long serialVersionUID = 3640173607729364665L;

	private final ContentTree contentTree;
	private final ThumbnailGenerator thumbnailGenerator;
	private final ServletCommon servletCommon;

	@SuppressFBWarnings(value = "EI_EXPOSE_REP2")
	public ThumbsServlet(final ContentTree contentTree, final ThumbnailGenerator thumbnailGenerator, final ServletCommon servletCommon) {
		super();
		this.contentTree = contentTree;
		this.thumbnailGenerator = thumbnailGenerator;
		this.servletCommon = servletCommon;
	}

	@Override
	protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
		final ContentItem item = this.servletCommon.itemFromPathWithPermissionOrError(req, resp);
		if (item == null) return;

		super.doGet(req, resp);
	}

	@Override
	public Resource getResource(final String pathInContext) {
		if (pathInContext.endsWith(".gz")) return null;

		// TODO check if actually allowed to generate for video?

		try {
			final String id = this.servletCommon.idFromPath(pathInContext, null);
			final ContentItem item = this.contentTree.getItem(id);
			if (item != null) {
				// TODO read dir prefs for video_thumbs prefs.
				if (this.thumbnailGenerator.supported(item.getFormat().getContentGroup(), true)) {
					final File thumbFile = this.thumbnailGenerator.generate(item);
					return Resource.newResource(thumbFile);
				}

				return null;
			}
		}
		catch (final MalformedURLException e) {
			LOG.warn("Failed to map resource '{}': {}", pathInContext, e.getMessage());
		}
		catch (final IOException e) {
			LOG.warn("Failed to serve resource '{}': {}", pathInContext, e.getMessage());
		}
		return null;
	}

}
