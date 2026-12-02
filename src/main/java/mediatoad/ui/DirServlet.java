package mediatoad.ui;

import java.io.File;
import java.io.IOException;
import java.math.BigInteger;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import javax.servlet.ServletException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.text.StringEscapeUtils;

import com.github.mustachejava.Mustache;
import com.google.common.net.UrlEscapers;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import mediatoad.C;
import mediatoad.auth.ReqAttr;
import mediatoad.auth.Users.User;
import mediatoad.db.DbCache;
import mediatoad.db.DirPrefs;
import mediatoad.db.FileData;
import mediatoad.db.MediaDb;
import mediatoad.db.TagFrequency;
import mediatoad.db.WritableMediaDb;
import mediatoad.db.search.DbSearchSyntax;
import mediatoad.media.ContentGroup;
import mediatoad.media.ContentItem;
import mediatoad.media.ContentItem.Order;
import mediatoad.media.ContentNode;
import mediatoad.media.ContentTree;
import mediatoad.media.ThumbnailGenerator;
import mediatoad.ui.templates.NodeIndexScope;
import mediatoad.ui.templates.PageScope;
import mediatoad.ui.templates.ResultGroupScope;
import mediatoad.util.FileHelper;
import mediatoad.util.GenTimer;

public class DirServlet extends HttpServlet {

	static final String PROXIED_FROM_INDEX_ATTR = "proxied_from_index";

	static final String PARAM_SORT = "sort";
	private static final int ITEMS_PER_PAGE = SearchServlet.MAX_RESULTS;

	private static final long serialVersionUID = 6207424145390666199L;

	private final ServletCommon servletCommon;
	private final ContentTree contentTree;
	private final ThumbnailGenerator thumbnailGenerator;
	private final MediaDb db;
	private final DbCache dbCache;
	private final Supplier<Mustache> nodeIndexTemplate;


	@SuppressFBWarnings(value = "EI_EXPOSE_REP2")
	public DirServlet(final ServletCommon servletCommon, final ContentTree contentTree, final ThumbnailGenerator thumbnailGenerator, final MediaDb db, final DbCache dbCache) {
		this.servletCommon = servletCommon;
		this.contentTree = contentTree;
		this.thumbnailGenerator = thumbnailGenerator;
		this.db = db;
		this.dbCache = dbCache;
		this.nodeIndexTemplate = servletCommon.mustacheTemplate("nodeindex.html");
	}

	@Override
	protected void doGet(final HttpServletRequest req, final HttpServletResponse resp) throws ServletException, IOException {
		final ContentNode node = getNodeFromPath(req, resp);
		if (node == null) return;

		final User user = ReqAttr.USER.get(req);
		if (!node.isUserAuth(user)) {
			ServletCommon.returnDenied(resp, user);
			return;
		}

		if (req.getPathInfo().endsWith(".zip")) {
			returnNodeAsZipFile(node, user, resp);
			return;
		}

		returnNodeAsHtml(req, resp, node, user);
	}

	@Override
	protected void doPost(final HttpServletRequest req, final HttpServletResponse resp) throws ServletException, IOException {
		final ContentNode node = getNodeFromPath(req, resp);
		if (node == null) return;

		final User user = ReqAttr.USER.get(req);
		if (!node.isUserAuth(user)) {
			ServletCommon.returnDenied(resp, user);
			return;
		}

		if ("setprefs".equals(req.getParameter("action"))) {
			setPrefs(node, req, resp);
		}
	}

	@SuppressWarnings("resource")
	private void returnNodeAsHtml(final HttpServletRequest req, final HttpServletResponse resp, final ContentNode node, final User user) throws IOException {
		final GenTimer genTimer = new GenTimer();

		final String sortRaw = ServletCommon.readParamWithDefault(req, resp, PARAM_SORT, "");
		if (sortRaw == null) return;
		final Integer limit = ServletCommon.readIntParamWithDefault(req, resp, SearchServlet.PARAM_PAGE_LIMIT, ITEMS_PER_PAGE, i -> i > 0);
		if (limit == null) return;
		final Integer offset = ServletCommon.readIntParamWithDefault(req, resp, SearchServlet.PARAM_PAGE_OFFSET, 0, i -> i >= 0);
		if (offset == null) return;

		// If proxied from IndexServlet then paths are relative to root.
		final String pathPrefix = req.getAttribute(PROXIED_FROM_INDEX_ATTR) != null ? "" : "../";
		final PageScope pageScope = this.servletCommon.pageScope(req, node.getTitle(), pathPrefix);
		if (node.getFile() != null && this.db != null) pageScope.setExtraQuery(DbSearchSyntax.makePathSearch(node.getFile()));

		final boolean isRoot = ContentGroup.ROOT.getId().equals(node.getId());
		final ResultGroupScope favouritesScope;
		final DirPrefs dirPrefs;
		if (isRoot) {
			genTimer.startSection("favs");

			favouritesScope = new ResultGroupScope("Favourites", null, null, pageScope);
			final List<ContentNode> favourites = readFavourites(user);
			appendNodes(favouritesScope, favourites);

			dirPrefs = DirPrefs.DEFAULT;
		}
		else {
			genTimer.startSection("prefs");
			dirPrefs = this.dbCache != null ? this.dbCache.nodePrefs(node.getId()) : DirPrefs.DEFAULT;

			favouritesScope = null;
			pageScope.setUpLinkPath(node.getParentId());
		}

		genTimer.startSection("auth");
		final List<ContentNode> nodesUserHasAuth = node.nodesUserHasAuth(user);
		final List<ContentItem> itemsUserHasAuth = node.itemsUserHasAuth(user);

		genTimer.startSection("node");
		final String listTitle = makeIndexTitle(node, nodesUserHasAuth, itemsUserHasAuth);
		final long nodeTotalFileLength = itemsUserHasAuth.stream().mapToLong(i -> i.getFileLength()).sum();

		final Order sort = dirPrefs.sortModified ? ContentItem.Order.MODIFIED_DESC : parseSort(sortRaw);
		final String sortParam = paramForSort(sort);
		if (sort != null) {
			itemsUserHasAuth.sort(sort);
		}
		final List<ContentItem> pageItems = itemsUserHasAuth.subList(offset, Math.min(itemsUserHasAuth.size(), offset + limit));

		final String nextPagePath;
		if (offset + limit < itemsUserHasAuth.size()) {
			final StringBuilder s = new StringBuilder("?");
			s.append(sortParam);
			if (s.length() > 1) s.append("&");
			s.append(SearchServlet.PARAM_PAGE_LIMIT).append("=").append(limit);
			s.append("&").append(SearchServlet.PARAM_PAGE_OFFSET).append("=").append(offset + limit);
			nextPagePath = s.toString();
		}
		else {
			nextPagePath = null;
		}

		genTimer.startSection("scope");
		final List<ResultGroupScope> collections = new ArrayList<>();
		final ResultGroupScope resultScope = new ResultGroupScope("Ungrouped", null, nextPagePath, pageScope);
		final NodeIndexScope nodeIndexScope = new NodeIndexScope(
				listTitle,
				favouritesScope,
				collections,
				resultScope,
				!isRoot,
				this.db != null && ReqAttr.ALLOW_EDIT_DIR_PREFS.get(req),
				dirPrefs.favourite,
				isRoot || sort == Order.MODIFIED_DESC,
				dirPrefs.videoThumbs,
				node.getId(),
				node.getFile() != null ? node.getFile().getName() : node.getTitle(),
				FileHelper.readableFileSize(nodeTotalFileLength));

		appendCollectionsAndNodes(collections, resultScope, nodesUserHasAuth, pageScope);

		genTimer.startSection("thumbs");
		final String linkQuery = "?" + ItemServlet.PARAM_NODE_ID + "=" + node.getId()
				+ (sort != null ? "&" + sortParam : "");
		for (final ContentItem i : pageItems) {
			resultScope.addContentItem(i, linkQuery, this.thumbnailGenerator, dirPrefs.videoThumbs);
		}

		genTimer.startSection("tags");
		maybeAppendTopTags(resultScope, node, user);

		// TODO this should probable go somewhere more generic, like IndexServlet.
		if (user != null) {
			if (isRoot) {
				pageScope.setDebugfooter(this.servletCommon.debugFooter());
			}
			pageScope.appendToDebugFooter("gen: " + genTimer.summarise());
		}

		ServletCommon.setHtmlContentType(resp);
		this.nodeIndexTemplate.get().execute(resp.getWriter(), new Object[] { pageScope, nodeIndexScope }).flush();
	}

	private static String makeIndexTitle(final ContentNode node, final List<ContentNode> nodesUserHasAuth, final List<ContentItem> itemsUserHasAuth) {
		final int nodeCount = nodesUserHasAuth.size();
		final int itemCount = itemsUserHasAuth.size();

		String listTitle = node.getTitle() + " (";
		if (nodeCount > 0) {
			listTitle += nodeCount + " dirs";
		}
		if (itemCount > 0) {
			if (nodeCount > 0) listTitle += ", ";
			listTitle += itemCount + " items";
		}
		listTitle += ")";
		return listTitle;
	}

	private static void appendCollectionsAndNodes(
			final List<ResultGroupScope> colScopes,
			final ResultGroupScope defScope,
			final List<ContentNode> nodes,
			final PageScope pageScope) {
		final Map<String, List<ContentNode>> cols = nodes.stream()
				.collect(Collectors.groupingBy(n -> StringUtils.stripToEmpty(n.getCollection()), TreeMap::new, Collectors.toList()));
		if (cols.size() <= 1) {
			appendNodes(defScope, nodes);
			return;
		}

		for (final Entry<String, List<ContentNode>> c : cols.entrySet()) {
			if ("".equals(c.getKey())) {
				appendNodes(defScope, c.getValue());
			}
			else {
				final ResultGroupScope group = new ResultGroupScope(c.getKey(), null, null, pageScope);
				appendNodes(group, c.getValue());
				colScopes.add(group);
			}
		}
	}

	private static void appendNodes(final ResultGroupScope scope, final List<ContentNode> nodes) {
		// TODO sort if sort mode set
		for (final ContentNode n : nodes) {
			scope.addLocalItem(C.DIR_PATH_PREFIX + n.getId(), n.getTitle());
		}
	}

	static Order parseSort(final String sortRaw) {
		if ("modified".equalsIgnoreCase(sortRaw)) {
			return ContentItem.Order.MODIFIED_DESC;
		}
		return null;
	}

	static String paramForSort(final Order order) {
		if (order == null) return "";
		switch (order) {
		case MODIFIED_DESC:
			return PARAM_SORT + "=" + "modified";
		default:
			return "";
		}
	}

	private void maybeAppendTopTags(final ResultGroupScope resultScope, final ContentNode node, final User user) throws IOException {
		if (this.dbCache == null) return;

		final File dir = node.getFile();
		final String pathPrefix = dir != null ? dir.getAbsolutePath() : null;
		if (pathPrefix == null && !ContentGroup.ROOT.getId().equals(node.getId())) return;

		final Set<BigInteger> authIds = this.contentTree.getAuthSet().authIdsForUser(user);
		try {
			final List<TagFrequency> topTags = this.dbCache.dirTopTags(authIds, pathPrefix, FileData.UNDEFINED_COLLECTION);
			addTagFrequenciesToScope(resultScope, node, topTags);
		}
		catch (final SQLException e) {
			throw new IOException(e);
		}
	}

	static void addTagFrequenciesToScope(final ResultGroupScope resultScope, final ContentNode node, final List<TagFrequency> topTags) {
		if (topTags == null) {
			resultScope.setNoTagsMsg("(loading...)");
			return;
		}

		for (final TagFrequency tag : topTags) {
			String query = DbSearchSyntax.makeSingleTagSearch(tag.getTag());
			if (node != null && node.getFile() != null) query += " " + DbSearchSyntax.makePathSearch(node.getFile());
			final String path = "search?query=" + StringEscapeUtils.escapeHtml4(UrlEscapers.urlFormParameterEscaper().escape(query));
			resultScope.addTopTag(path, tag.getTag(), tag.getCount());
		}
	}

	private static void returnNodeAsZipFile(final ContentNode node, final User user, final HttpServletResponse resp) throws IOException {
		resp.setContentType("application/zip");
		final ZipOutputStream zo = new ZipOutputStream(resp.getOutputStream());
		zo.setLevel(Deflater.NO_COMPRESSION);  // No point try to compress media files.

		final List<ContentItem> items = node.itemsUserHasAuth(user);
		for (final ContentItem i : items) {
			final ZipEntry e = new ZipEntry(i.getFile().getName());
			e.setSize(i.getFileLength());
			e.setTime(i.getModifiedMillis());
			zo.putNextEntry(e);
			FileUtils.copyFile(i.getFile(), zo);
			zo.closeEntry();
		}

		zo.flush();
		zo.close();
		resp.flushBuffer();
	}

	private List<ContentNode> readFavourites(final User user) throws IOException {
		if (this.db == null) return Collections.emptyList();

		final Map<String, String> pathToValue;
		try {
			pathToValue = this.db.getAllNodePref(DirPrefs.PREF_KEY_FAVOURITE);
		}
		catch (final SQLException e) {
			throw new IOException(e);
		}

		final List<ContentNode> ret = new ArrayList<>();
		for (final Entry<String, String> e : pathToValue.entrySet()) {
			if (!Boolean.parseBoolean(e.getValue())) continue;

			final ContentNode node = this.contentTree.getNode(e.getKey());
			if (node == null || !node.isUserAuth(user)) continue;
			ret.add(node);
		}
		return ret;
	}


	private void setPrefs(final ContentNode node, final HttpServletRequest req, final HttpServletResponse resp) throws IOException {
		if (!ReqAttr.ALLOW_EDIT_DIR_PREFS.get(req) || node.getFile() == null) {
			ServletCommon.returnForbidden(resp);
			return;
		}

		final Boolean favourite = Boolean.valueOf(req.getParameter(DirPrefs.PREF_KEY_FAVOURITE));
		final Boolean sortModified = Boolean.valueOf(req.getParameter(DirPrefs.PREF_KEY_SORT_MODIFIED));
		final Boolean videoThumbs = Boolean.valueOf(req.getParameter(DirPrefs.PREF_KEY_VIDEO_THUMBS));

		try (final WritableMediaDb w = this.db.getWritable()) {
			w.setNodePref(node.getId(), DirPrefs.PREF_KEY_FAVOURITE, favourite.booleanValue() ? Boolean.TRUE.toString() : null);
			w.setNodePref(node.getId(), DirPrefs.PREF_KEY_SORT_MODIFIED, sortModified.booleanValue() ? Boolean.TRUE.toString() : null);
			w.setNodePref(node.getId(), DirPrefs.PREF_KEY_VIDEO_THUMBS, videoThumbs.booleanValue() ? Boolean.TRUE.toString() : null);
			w.commit();
		}
		catch (final SQLException e) {
			throw new IOException(e);
		}

		this.dbCache.invalidateNodePrefs(node.getId());
		ServletCommon.returnRedirect(resp, HttpServletResponse.SC_SEE_OTHER, node.getId(), "Prefs saved.");
	}

	private ContentNode getNodeFromPath(final HttpServletRequest req, final HttpServletResponse resp) throws IOException {
		final String id = this.servletCommon.idFromPath(req.getPathInfo(), ContentGroup.ROOT.getId());
		if (id == null) {
			ServletCommon.returnStatus(resp, HttpServletResponse.SC_BAD_REQUEST, "ID missing.");
			return null;
		}
		final ContentNode node = this.contentTree.getNode(id);
		if (node == null) {
			ServletCommon.returnStatus(resp, HttpServletResponse.SC_BAD_REQUEST, "Invalid ID.");
			return null;
		}
		return node;
	}

}
