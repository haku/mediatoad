package mediatoad.ui;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Base64;
import java.util.Base64.Encoder;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import javax.servlet.ServletException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.text.StringEscapeUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.mustachejava.Mustache;
import com.google.common.collect.ImmutableSet;
import com.google.common.net.UrlEscapers;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import mediatoad.C;
import mediatoad.auth.AuthList.AccessType;
import mediatoad.auth.Permission;
import mediatoad.auth.ReqAttr;
import mediatoad.auth.Users.User;
import mediatoad.db.FileData;
import mediatoad.db.MediaDb;
import mediatoad.db.Playback;
import mediatoad.db.Tag;
import mediatoad.db.TagAutocompleter;
import mediatoad.db.WritableMediaDb;
import mediatoad.db.search.DbSearchParser;
import mediatoad.db.search.DbSearchSyntax;
import mediatoad.media.ContentGroup;
import mediatoad.media.ContentItem;
import mediatoad.media.ContentItem.Order;
import mediatoad.media.ContentNode;
import mediatoad.media.ContentTree;
import mediatoad.media.MediaFormat;
import mediatoad.ui.templates.ItemScope;
import mediatoad.ui.templates.PageScope;
import mediatoad.util.FileHelper;
import mediatoad.util.StringHelper;

public class ItemServlet extends HttpServlet {

	private static final int PREV_NEXT_SEARCH_DISTANCE = 10;
	static final String PARAM_NODE_ID = "node";
	private static final String PARAM_PREV_ID = "previd";
	private static final String PARAM_PREV_OFFSET = "prevoffset";
	private static final String PARAM_NEXT_ID = "nextid";
	private static final String PARAM_NEXT_OFFSET = "nextoffset";

	private static final Set<ContentGroup> VIEWABLE_FORMATS = ImmutableSet.of(ContentGroup.IMAGE, ContentGroup.VIDEO, ContentGroup.AUDIO, ContentGroup.DOCUMENT);

	// https://developer.mozilla.org/en-US/docs/Web/Media/Formats/Containers
	// a best-effort guess at what is worth trying to play in a <video> and <audio> tags.
	private static final Set<MediaFormat> HTML_VIDEO_FORMATS = ImmutableSet.of(
			MediaFormat.MP4,
			MediaFormat.OGV,
			MediaFormat.WEBM);
	private static final Set<MediaFormat> HTML_SUBTITLE_FORMATS = ImmutableSet.of(
			MediaFormat.VTT);
	private static final Set<MediaFormat> HTML_AUDIO_FORMATS = ImmutableSet.of(
			MediaFormat.FLAC,
			MediaFormat.M4A,
			MediaFormat.MP3,
			MediaFormat.OGA,
			MediaFormat.OGG,
			MediaFormat.WAV);

	private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z");
	private static final Logger LOG = LoggerFactory.getLogger(ItemServlet.class);
	private static final long serialVersionUID = 3431697675845091273L;

	private final ServletCommon servletCommon;
	private final ContentTree contentTree;
	private final MediaDb mediaDb;
	private final Supplier<Mustache> pageTemplate;
	private final TagAutocompleter tagAutocompleter;

	@SuppressFBWarnings(value = "EI_EXPOSE_REP2")
	public ItemServlet(final ServletCommon servletCommon, final ContentTree contentTree, final MediaDb mediaDb, final TagAutocompleter tagAutocompleter) {
		this.servletCommon = servletCommon;
		this.contentTree = contentTree;
		this.mediaDb = mediaDb;
		this.tagAutocompleter = tagAutocompleter;
		this.pageTemplate = servletCommon.mustacheTemplate("item.html");
	}

	@SuppressFBWarnings("VA_FORMAT_STRING_USES_NEWLINE")
	@SuppressWarnings("resource")
	@Override
	protected void doGet(final HttpServletRequest req, final HttpServletResponse resp) throws ServletException, IOException {
		final ContentItem item = this.servletCommon.itemFromPathWithPermissionOrError(req, resp);
		if (item == null) return;

		final ContentNode node;
		final String nodeIdParam = ServletCommon.readParamWithDefault(req, resp, PARAM_NODE_ID, null);
		if (nodeIdParam != null) {
			node = this.contentTree.getNode(nodeIdParam);
			if (node != null && !node.hasItemWithId(item.getId())) {  // Otherwise node param would be a security bypass.
				ServletCommon.returnForbidden(resp);
				return;
			}
		}
		else {
			node = this.contentTree.getNode(item.getParentId());
		}

		final User user = ReqAttr.USER.get(req);
		if (node == null || (!node.isUserAuth(user) && !item.isUserAuth(user))) {
			ServletCommon.returnDenied(resp, user);
			return;
		}
		final Set<BigInteger> authIds = this.contentTree.getAuthSet().authIdsForUser(user);

		final PageScope pageScope = this.servletCommon.pageScope(req, item.getTitle(), "../");
		final ItemScope itemScope = new ItemScope();
		final String editReqQueryParms = printPrevNextLinks(req, resp, item, node, user, authIds, pageScope, itemScope);

		if (itemScope.prevnext_title == null) itemScope.prevnext_title = item.getTitle();
		itemScope.item_id = item.getId();
		itemScope.type = item.getFormat().getMime();
		itemScope.is_img = item.getFormat().getContentGroup() == ContentGroup.IMAGE;
		itemScope.is_video = HTML_VIDEO_FORMATS.contains(item.getFormat());
		itemScope.is_audio = HTML_AUDIO_FORMATS.contains(item.getFormat());
		itemScope.is_doc = item.getFormat().getContentGroup() == ContentGroup.DOCUMENT;
		itemScope.is_other = !itemScope.is_img && !itemScope.is_video && !itemScope.is_audio && !itemScope.is_doc;

		itemScope.item_path = "../" + C.CONTENT_PATH_PREFIX + item.getId() + "." + item.getFormat().getExt();
		final ContentItem art = item.getArt();
		if (art != null) itemScope.art_path = "../" + C.CONTENT_PATH_PREFIX + art.getId() + "." + art.getFormat().getExt();
		itemScope.item_file_name = item.getFile().getName();
		itemScope.dir_path = "../d/" + node.getId();
		itemScope.dir_name = node.getTitle();

		item.withEachAttachment(a -> {
			if (!HTML_SUBTITLE_FORMATS.contains(a.getFormat())) return;
			final String path = "../" + C.CONTENT_PATH_PREFIX + a.getId() + "." + a.getFormat().getExt();
			itemScope.addSubtitles(path, a);
		});

		if (this.mediaDb != null) {
			final boolean allowEditTags = ReqAttr.ALLOW_EDIT_TAGS.get(req)
					&& (!node.hasAuthList()
							|| node.getAuthList().getAccessType() == AccessType.DEFAULT_ALL_USERS
							|| node.isUserAuthWithPermission(user, Permission.EDITTAGS));
			final boolean editMode = allowEditTags && "true".equalsIgnoreCase(req.getParameter("edit"));
			itemScope.edit_tags = editMode;

			try {
				addTagsToScope(item, editMode, itemScope);
			}
			catch (final SQLException e) {
				throw new IOException(e);
			}

			if (allowEditTags) {
				itemScope.tags_edit_path = "?edit=true" + editReqQueryParms;
				itemScope.tags_post_path = "?" + editReqQueryParms;
				itemScope.autofocus_add_tag = "addtag".equals(req.getParameter("autofocus"));
			}
		}

		final FileData fileData;
		final Playback playback;
		if (this.mediaDb != null) {
			try {
				fileData = this.mediaDb.getFileData(item.getFile());
				playback = this.mediaDb.getPlayback(item.getId());
			}
			catch (final SQLException e) {
				throw new IOException(e);
			}
		}
		else {
			fileData = null;
			playback = null;
		}
		final String absolutePath = item.getFile().getAbsolutePath();

		final StringBuilder details = new StringBuilder();
		details.append("\n").append(item.getTitle());
		if (item.getWidth() > 0 && item.getHeight() > 0) {
			details.append("\n").append(item.getWidth()).append(" × ").append(item.getHeight());
		}
		if (fileData != null) details.append("\n").append(FileHelper.readableFileSize(fileData.getSize()));

		if (playback != null) {
			if (playback.getStartCount() > 0) details.append(String.format("\nplays:    %s / %s  (started/completed)", playback.getStartCount(), playback.getCompleteCount()));
			if (playback.getLastPlayedMillis() > 0) details.append("\nplayed:   ").append(formatDate(playback.getLastPlayedMillis()));
			if (playback.getAddedMillis() > 0)      details.append("\nadded:    ").append(formatDate(playback.getAddedMillis()));
			if (playback.isExcluded()) details.append("\nexcluded");
		}

		details.append("\ncreated:  ").append(formatDate(item.getCreatedMillis()));
		details.append("\nmodified: ").append(formatDate(item.getModifiedMillis()));

		if (fileData != null) details.append("\nMD5:      ").append(fileData.getMd5());
		details.append("\n").append(absolutePath);
		item.withEachAttachment(a -> {
			details.append("\nattachment: ").append(a.getFile().getAbsolutePath()).append(" (").append(a.getFormat().getMime()).append(")");
		});

		if (this.mediaDb != null && fileData != null) {
			try {
				final Collection<String> duplicates = this.mediaDb.getFilesWithHash(authIds, fileData.getHash());
				if (duplicates.size() > 1) {
					details.append("\n\nduplicates:");
					for (final String path : duplicates) {
						if (path.equals(absolutePath)) continue;
						details.append("\n").append(path);
					}
				}
			}
			catch (final SQLException e) {
				throw new IOException(e);
			}
		}

		itemScope.details = details.toString().strip();

		ServletCommon.setHtmlContentType(resp);
		this.pageTemplate.get().execute(resp.getWriter(), new Object[] { pageScope, itemScope }).flush();
	}

	private static String formatDate(final long millis) {
		return DATE_FORMAT.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()));
	}

	/**
	 * Returns query params for paths to self for POSTs.
	 * return always starts with '?'.
	 */
	private String printPrevNextLinks(
			final HttpServletRequest req,
			final HttpServletResponse resp,
			final ContentItem item,
			final ContentNode node,
			final User user,
			final Set<BigInteger> authIds,
			final PageScope pageScope,
			final ItemScope itemScope) throws IOException {
		final String query = StringUtils.trimToNull(req.getParameter(SearchServlet.PARAM_QUERY));
		final String prevIdParam = ServletCommon.readParamWithDefault(req, resp, PARAM_PREV_ID, null);
		final String nextIdParam = ServletCommon.readParamWithDefault(req, resp, PARAM_NEXT_ID, null);
		final List<ContentItem> results;
		final Integer searchOffset;
		final String sortParam;
		if (query != null) {
			if (this.mediaDb == null) return "";

			final Integer prevOffsetParam = ServletCommon.readIntParamWithDefault(req, resp, PARAM_PREV_OFFSET, null, i -> i >= 0);
			final Integer nextOffsetParam = ServletCommon.readIntParamWithDefault(req, resp, PARAM_NEXT_OFFSET, null, i -> i >= 0);
			if ((prevIdParam != null && prevOffsetParam != null) || (nextIdParam != null && nextOffsetParam != null)) {
				return printPrevNextLinksHtml(pageScope, itemScope, query, null, null, prevIdParam, nextIdParam, prevOffsetParam, nextOffsetParam);
			}

			final Integer offsetParam = ServletCommon.readIntParamWithDefault(req, resp, SearchServlet.PARAM_PAGE_OFFSET, 0, i -> i >= 0);
			if (offsetParam == null) return "";
			itemScope.prevnext_title = String.valueOf(offsetParam + 1);

			searchOffset = Math.max(offsetParam - PREV_NEXT_SEARCH_DISTANCE, 0);
			final List<String> ids;
			try {
				final Set<String> authTags = user != null ? user.getAuthTags() : null;
				ids = DbSearchParser.INSTANCE.parseSearch(query, authIds, authTags, SearchServlet.RESULT_SORT_ORDER)
						.execute(this.mediaDb, PREV_NEXT_SEARCH_DISTANCE * 2, searchOffset);
			}
			catch (final SQLException e) {
				throw new IOException("Failed to make prev/next links: " + StringEscapeUtils.escapeHtml4(e.toString()));
			}
			results = this.contentTree.getItemsForIds(ids, user);

			sortParam = null;
		}
		else {
			final String sortRaw = ServletCommon.readParamWithDefault(req, resp, DirServlet.PARAM_SORT, "");
			if (sortRaw == null) return "";
			final Order sort = DirServlet.parseSort(sortRaw);
			sortParam = sort != null ? sortRaw : null;

			if (prevIdParam != null || nextIdParam != null) {
				return printPrevNextLinksHtml(pageScope, itemScope, null, sortParam, node, prevIdParam, nextIdParam, null, null);
			}

			results = node.itemsUserHasAuth(user);
			if (sort != null) {
				results.sort(sort);
			}

			searchOffset = null;
		}

		int thisI = -1;
		int prevI = -1;
		int nextI = -1;
		for (int i = 0; i < results.size(); i++) {
			if (item.getId().equals(results.get(i).getId())) {
				thisI = i;
				prevI = i - 1;
				nextI = i + 1;
				break;
			}
		}

		if (itemScope.prevnext_title == null) {
			itemScope.prevnext_title = (thisI + 1) + "/" + results.size();
		}

		ContentItem prevItem = null;
		ContentItem nextItem = null;
		if (prevI >= 0) {
			for (int i = prevI; i >= 0; i--) {
				final ContentItem ci = results.get(i);
				if (!VIEWABLE_FORMATS.contains(ci.getFormat().getContentGroup())) continue;
				prevI = i;
				prevItem = ci;
				break;
			}
		}
		if (nextI >= 0 && nextI < results.size()) {
			for (int i = nextI; i < results.size(); i++) {
				final ContentItem ci = results.get(i);
				if (!VIEWABLE_FORMATS.contains(ci.getFormat().getContentGroup())) continue;
				nextI = i;
				nextItem = ci;
				break;
			}
		}

		final String prevId = prevItem != null ? prevItem.getId() : null;
		final String nextId = nextItem != null ? nextItem.getId() : null;
		final Integer prevOffset = searchOffset != null ? searchOffset + prevI : null;
		final Integer nextOffset = searchOffset != null ? searchOffset + nextI : null;

		return printPrevNextLinksHtml(pageScope, itemScope, query, sortParam, node, prevId, nextId, prevOffset, nextOffset);
	}

	/**
	 * return always starts with '?'.
	 */
	private static String printPrevNextLinksHtml(
			final PageScope pageScope,
			final ItemScope itemScope,
			final String query,
			final String sort,
			final ContentNode node,
			final String prevId,
			final String nextId,
			final Integer prevOffset,
			final Integer nextOffset) {
		final StringBuilder editReqQueryParms = new StringBuilder();
		final String linkQuery;
		final String allPath;
		if (query != null) {
			final String searchQueryParam = SearchServlet.PARAM_QUERY + "="
					+ StringEscapeUtils.escapeHtml4(UrlEscapers.urlFormParameterEscaper().escape(query));
			editReqQueryParms.append("&").append(searchQueryParam);
			allPath = "../search?" + searchQueryParam;  // TODO extract path to constant.
			linkQuery = "?" + searchQueryParam + "&" + SearchServlet.PARAM_PAGE_OFFSET + "=";
		}
		else {
			editReqQueryParms.append("&").append(PARAM_NODE_ID).append("=").append(node.getId());

			final String sortParam;
			if (sort != null) {
				sortParam = DirServlet.PARAM_SORT + "=" + sort;
				editReqQueryParms.append("&").append(sortParam);
			}
			else {
				sortParam = null;
			}

			allPath = "../d/" + node.getId() + (sortParam != null ? "?" + sortParam : "");
			linkQuery = "?" + PARAM_NODE_ID + "=" + node.getId() + (sortParam != null ? "&" + sortParam : "");
		}

		pageScope.setUpLinkPath(allPath);

		if (prevId != null) {
			itemScope.previous_path = prevId;
			if (linkQuery != null) itemScope.previous_path += linkQuery;
			if (prevOffset != null) itemScope.previous_path += prevOffset;

			editReqQueryParms.append("&").append(PARAM_PREV_ID).append("=").append(prevId);
			if (prevOffset != null) editReqQueryParms.append("&").append(PARAM_PREV_OFFSET).append("=").append(prevOffset);
		}

		if (nextId != null) {
			itemScope.next_path = nextId;
			if (linkQuery != null) itemScope.next_path += linkQuery;
			if (nextOffset != null) itemScope.next_path += nextOffset;

			editReqQueryParms.append("&").append(PARAM_NEXT_ID).append("=").append(nextId);
			if (nextOffset != null) editReqQueryParms.append("&").append(PARAM_NEXT_OFFSET).append("=").append(nextOffset);
		}

		return editReqQueryParms.toString();
	}

	private void addTagsToScope(final ContentItem item, final boolean editMode, final ItemScope itemScope) throws SQLException {
		final Collection<Tag> tags = this.mediaDb.getTags(item.getId(), editMode, false);
		for (final Tag tag : tags) {
			final String path = "../search?query=" + StringEscapeUtils.escapeHtml4(
					UrlEscapers.urlFormParameterEscaper().escape(
							DbSearchSyntax.makeSingleTagSearch(tag.getTag())));

			final Encoder encoder = Base64.getUrlEncoder().withoutPadding();
			final String b64tag = encoder.encodeToString(tag.getTag().getBytes(StandardCharsets.UTF_8))
					+ ":" + encoder.encodeToString(tag.getCls().getBytes(StandardCharsets.UTF_8));

			itemScope.addTag(tag.getTag(), tag.getCls(), path, b64tag);
		}
	}

	@SuppressFBWarnings("CRLF_INJECTION_LOGS")
	@Override
	protected void doPost(final HttpServletRequest req, final HttpServletResponse resp) throws ServletException, IOException {
		if (this.mediaDb == null) {
			ServletCommon.returnStatus(resp, HttpServletResponse.SC_METHOD_NOT_ALLOWED, "Can not store tags when --db is not specified.");
			return;
		}

		if (!ReqAttr.ALLOW_EDIT_TAGS.get(req)) {
			ServletCommon.returnForbidden(resp);
			return;
		}

		final ContentItem item = this.servletCommon.itemFromPathWithPermissionOrError(req, resp, (node, user) ->
				!node.hasAuthList()
				|| node.getAuthList().getAccessType() == AccessType.DEFAULT_ALL_USERS
				|| node.isUserAuthWithPermission(user, Permission.EDITTAGS));
		if (item == null) return;

		final User user = ReqAttr.USER.get(req);

		if ("addtag".equalsIgnoreCase(req.getParameter("action"))) {
			final String tag = ServletCommon.readRequiredParam(req, resp, "addTag", 1);
			if (tag == null) {
				ServletCommon.returnStatus(resp, HttpServletResponse.SC_BAD_REQUEST, "Param missing: tag");
				return;
			}
			// TODO decide on some proper tag validation rules.
			if (tag.length() > 100) {
				ServletCommon.returnStatus(resp, HttpServletResponse.SC_BAD_REQUEST, "Param too long: tag");
				return;
			}

			try (final WritableMediaDb w = this.mediaDb.getWritable()) {
				w.addTag(item.getId(), tag, System.currentTimeMillis());
				w.commit();
			}
			catch (final SQLException e) {
				throw new IOException(e);
			}
			LOG.info("{} added tag to {}: {}", user.getUsername(), item.getId(), StringHelper.escapeNewLines(tag));
			ServletCommon.returnRedirect(resp, HttpServletResponse.SC_SEE_OTHER, item.getId() + ServletCommon.queryWithParam(req, "autofocus=addtag"), "Tag added.");

			// TODO this should probably be integrated somewhere more central so that other tag changes are also taken into account.
			this.tagAutocompleter.addOrIncrementTag(tag);
		}
		else if ("rmtags".equalsIgnoreCase(req.getParameter("action"))) {
			final String[] b64tagsandclss = ServletCommon.readRequiredParams(req, resp, "b64tag", 1);
			if (b64tagsandclss == null) return;

			final String[] tags = new String[b64tagsandclss.length];
			final String[] clss = new String[tags.length];
			for (int i = 0; i < b64tagsandclss.length; i++) {
				final String b64tagandcls = b64tagsandclss[i];
				final int x = b64tagandcls.indexOf(":");
				if (x <= 0) {
					ServletCommon.returnStatus(resp, HttpServletResponse.SC_BAD_REQUEST, "Param invalid: b64tag");
					return;
				}
				tags[i] = new String(Base64.getDecoder().decode(b64tagandcls.substring(0, x)), StandardCharsets.UTF_8);
				clss[i] = new String(Base64.getDecoder().decode(b64tagandcls.substring(x + 1)), StandardCharsets.UTF_8);
			}
			try (final WritableMediaDb w = this.mediaDb.getWritable()) {
				for (int i = 0; i < tags.length; i++) {
					w.setTagModifiedAndDeleted(item.getId(), tags[i], clss[i], true, System.currentTimeMillis());
				}
				w.commit();
			}
			catch (final SQLException e) {
				throw new IOException(e);
			}
			// TODO decode b64tagsandclss.
			LOG.info("{} rm tags from {}: {}", user.getUsername(), item.getId(), StringHelper.escapeNewLines(Arrays.toString(b64tagsandclss)));
			ServletCommon.returnRedirect(resp, HttpServletResponse.SC_SEE_OTHER, item.getId() + ServletCommon.query(req), "Tags removed.");

			// TODO this should probably be integrated somewhere more central so that other tag changes are also taken into account.
			for (final String tag : tags) {
				this.tagAutocompleter.decrementTag(tag);
			}
		}
		else {
			ServletCommon.returnStatus(resp, HttpServletResponse.SC_BAD_REQUEST, "Invalid action.");
		}
	}

}
