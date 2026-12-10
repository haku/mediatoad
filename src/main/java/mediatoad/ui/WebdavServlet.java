package mediatoad.ui;

import java.io.IOException;
import java.io.PrintWriter;
import java.math.BigInteger;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;

import javax.servlet.ServletException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import mediatoad.C;
import mediatoad.auth.ReqAttr;
import mediatoad.auth.Users.User;
import mediatoad.db.MediaDb;
import mediatoad.db.search.DbSearchParser;
import mediatoad.db.search.DbSearchParser.DbSearch;
import mediatoad.db.search.SortColumn;
import mediatoad.media.ContentGroup;
import mediatoad.media.ContentItem;
import mediatoad.media.ContentNode;
import mediatoad.media.ContentTree;
import mediatoad.ui.RequestPaths.SearchPath;
import mediatoad.util.StringHelper;

public class WebdavServlet extends HttpServlet {

	private static final int MAX_SEARCH_ITEMS = 1000;
	private static final long serialVersionUID = 440497706656450276L;

	private final ContentTree contentTree;
	private final MediaDb db;
	private final ServletCommon servletCommon;

	@SuppressFBWarnings(value = "EI_EXPOSE_REP2")
	public WebdavServlet(final ContentTree contentTree, final MediaDb db, final ServletCommon servletCommon) {
		this.contentTree = contentTree;
		this.db = db;
		this.servletCommon = servletCommon;
	}

	@Override
	protected void service(final HttpServletRequest req, final HttpServletResponse resp) throws ServletException, IOException {
		if ("PROPFIND".equals(req.getMethod())) {
			doPropfind(req, resp);
			return;
		}
		super.service(req, resp);
	}

	@Override
	protected void doOptions(final HttpServletRequest req, final HttpServletResponse resp) throws ServletException, IOException {
		resp.setHeader("Allow", "GET,HEAD,PROPFIND");
		resp.setHeader("DAV", "1");
	}

	// http://www.webdav.org/specs/rfc4918.html
	protected void doPropfind(final HttpServletRequest req, final HttpServletResponse resp) throws ServletException, IOException {
		final User user = ReqAttr.USER.get(req);

		final String depth = req.getHeader("Depth");
		if (depth == null) {
			ServletCommon.returnStatus(resp, HttpServletResponse.SC_BAD_REQUEST, "Missing depth header.");
			return;
		}
		if (!"0".equals(depth) && !"1".equals(depth)) {
			ServletCommon.returnStatus(resp, HttpServletResponse.SC_BAD_REQUEST, "Unsupported depth: " + depth);
			return;
		}

		if (req.getPathInfo().startsWith("/" + C.SEARCH_PATH_PREFIX)) {
			searchReq(req, resp, user, depth);
		}
		else {
			dirOrFileReq(req, resp, user, depth);
		}
	}

	@SuppressWarnings("resource")
	private void searchReq(final HttpServletRequest req, final HttpServletResponse resp, final User user, final String depth) throws IOException {
		final PrintWriter w = startXmlResp(resp);
		final String dirPath = StringHelper.removeSuffix(req.getRequestURI(), "/");

		final SearchPath searchPath = RequestPaths.parseSearchPath(req.getPathInfo());
		if (searchPath.query.length() > 0) {
			if (searchPath.file.length() > 0) {
				// TODO be less lazy.
				resp.reset();
				dirOrFileReq(req, resp, user, depth);
				return;
			}
			else {
				Webdav.appendPropfindDir(w, dirPath, searchPath.query, System.currentTimeMillis());
				if ("1".equals(depth)) {
					final List<ContentItem> results = runQuery(user, searchPath.query);
					for (final ContentItem i : results) {
						Webdav.appendPropfindItem(w, i, i.getId() + "." + i.getFormat().getExt());
					}
				}
			}
		}
		else {
			Webdav.appendPropfindDir(w, dirPath, "search", System.currentTimeMillis());
		}

		endXmlResp(w);
	}

	private List<ContentItem> runQuery(final User user, final String query) throws IOException {
		try {
			final Set<BigInteger> authIds = this.contentTree.getAuthSet().authIdsForUser(user);
			final Set<String> authTags = user != null ? user.getAuthTags() : null;
			final DbSearch search = DbSearchParser.INSTANCE.parseSearch(query, authIds, authTags, SortColumn.FILE_PATH.asc());
			final List<String> ids = search.execute(this.db, MAX_SEARCH_ITEMS, 0);
			return this.contentTree.getItemsForIds(ids, user);
		}
		catch (final SQLException e) {
			throw new IOException(e);
		}
	}

	private void dirOrFileReq(final HttpServletRequest req, final HttpServletResponse resp, final User user, final String depth) throws IOException {
		final String id = this.servletCommon.idFromPath(req.getPathInfo(), ContentGroup.ROOT.getId());
		final ContentNode node = this.contentTree.getNode(id);
		final ContentItem item = node != null ? null : this.contentTree.getItem(id);
		if (node == null && item == null) {
			ServletCommon.returnStatus(resp, HttpServletResponse.SC_NOT_FOUND, "Not found: " + req.getPathInfo());
			return;
		}
		if (node != null && !node.isUserAuth(user)) {
			ServletCommon.returnDenied(resp, user);
			return;
		}

		@SuppressWarnings("resource")
		final PrintWriter w = startXmlResp(resp);

		if (node != null) {
			Webdav.appendPropfindNode(req, user, w, node, false);
			if ("1".equals(depth)) {
				node.withEachNode(n -> Webdav.appendPropfindNode(req, user, w, n, true));
				node.withEachItem(i -> Webdav.appendPropfindItem(req, w, i, true));
			}
		}
		else {
			Webdav.appendPropfindItem(req, w, item, false);
		}

		endXmlResp(w);
	}

	private static PrintWriter startXmlResp(final HttpServletResponse resp) throws IOException {
		resp.setStatus(207);
		resp.setCharacterEncoding("UTF-8");
		resp.setContentType("application/xml");

		final PrintWriter w = resp.getWriter();
		w.println("<?xml version=\"1.0\" encoding=\"utf-8\" ?>");
		w.println("<D:multistatus xmlns:D=\"DAV:\">");
		return w;
	}

	private static void endXmlResp(final PrintWriter w) {
		w.println("</D:multistatus>");
	}

}
