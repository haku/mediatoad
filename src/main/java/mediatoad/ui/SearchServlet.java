package mediatoad.ui;

import java.io.IOException;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import javax.servlet.ServletException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.text.StringEscapeUtils;
import org.jupnp.UpnpService;
import org.jupnp.model.ModelUtil;
import org.jupnp.model.action.ActionInvocation;
import org.jupnp.model.message.UpnpResponse;
import org.jupnp.model.meta.RemoteDevice;
import org.jupnp.model.meta.RemoteService;
import org.jupnp.model.meta.Service;
import org.jupnp.model.types.ServiceType;
import org.jupnp.support.contentdirectory.callback.Search;
import org.jupnp.support.model.DIDLContent;
import org.jupnp.support.model.Res;
import org.jupnp.support.model.SortCriterion;
import org.jupnp.support.model.item.Item;

import com.github.mustachejava.Mustache;
import com.google.common.base.Strings;
import com.google.common.net.UrlEscapers;
import com.google.common.util.concurrent.ListenableFuture;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import mediatoad.C;
import mediatoad.auth.ReqAttr;
import mediatoad.auth.Users.User;
import mediatoad.db.DbCache;
import mediatoad.db.DirPrefs;
import mediatoad.db.MediaDb;
import mediatoad.db.TagFrequency;
import mediatoad.db.search.DbSearchParser;
import mediatoad.db.search.DbSearchParser.DbSearch;
import mediatoad.db.search.DbSearchSyntax;
import mediatoad.db.search.SortColumn;
import mediatoad.db.search.SortColumn.SortOrder;
import mediatoad.dlnaserver.SearchEngine;
import mediatoad.media.ContentGroup;
import mediatoad.media.ContentItem;
import mediatoad.media.ContentNode;
import mediatoad.media.ContentServlet;
import mediatoad.media.ContentTree;
import mediatoad.media.ThumbnailGenerator;
import mediatoad.rpc.MediaGrpc.MediaFutureStub;
import mediatoad.rpc.MediaToadProto.MediaItem;
import mediatoad.rpc.MediaToadProto.SearchReply;
import mediatoad.rpc.MediaToadProto.SearchRequest;
import mediatoad.rpc.client.RemoteInstance;
import mediatoad.rpc.client.RpcClient;
import mediatoad.ui.RequestPaths.SearchPath;
import mediatoad.ui.templates.PageScope;
import mediatoad.ui.templates.ResultGroupScope;
import mediatoad.ui.templates.SearchResultsScope;
import mediatoad.util.FileHelper;
import mediatoad.util.GenTimer;

public class SearchServlet extends HttpServlet {

	static final String PARAM_QUERY = "query";
	static final String PARAM_EXTRA_QUERY = "extra_query";
	static final String PARAM_PAGE_LIMIT = "limit";
	static final String PARAM_PAGE_OFFSET = "offset";
	static final String PARAM_REMOTE = "remote";
	static final String PARAM_FORMAT = "format";
	static final SortOrder RESULT_SORT_ORDER = SortColumn.MODIFIED.desc();

	static final int MAX_RESULTS = 500;
	private static final String ROOT_CONTENT_ID = "0"; // Root id of '0' is in the spec.
	private static final ServiceType CONTENT_DIRECTORY_TYPE = ServiceType.valueOf("urn:schemas-upnp-org:service:ContentDirectory:1");

	private static final String FORMAT_HTML = "html";
	private static final String FORMAT_TXT = "txt";

	private static final long serialVersionUID = -3882119061427383748L;

	private final ServletCommon servletCommon;
	private final ContentTree contentTree;
	private final ContentServlet contentServlet;
	private final MediaDb mediaDb;
	private final DbCache dbCache;
	private final UpnpService upnpService;
	private final RpcClient rpcClient;
	private final ThumbnailGenerator thumbnailGenerator;
	private final SearchEngine searchEngine;
	private final Supplier<Mustache> resultsTemplateHtml;
	private final Supplier<Mustache> resultsTemplateTxt;

	public SearchServlet(final ServletCommon servletCommon, final ContentTree contentTree, ContentServlet contentServlet, final MediaDb mediaDb, final DbCache dbCache, final UpnpService upnpService, final RpcClient rpcClient, final ThumbnailGenerator thumbnailGenerator) {
		this(servletCommon, contentTree, contentServlet, mediaDb, dbCache, upnpService, rpcClient, thumbnailGenerator, new SearchEngine());
	}

	protected SearchServlet(final ServletCommon servletCommon, final ContentTree contentTree, ContentServlet contentServlet, final MediaDb mediaDb, final DbCache dbCache, final UpnpService upnpService, final RpcClient rpcClient, final ThumbnailGenerator thumbnailGenerator, final SearchEngine searchEngine) {
		this.servletCommon = servletCommon;
		this.contentTree = contentTree;
		this.contentServlet = contentServlet;
		this.mediaDb = mediaDb;
		this.dbCache = dbCache;
		this.rpcClient = rpcClient;
		this.upnpService = upnpService;
		this.thumbnailGenerator = thumbnailGenerator;
		this.searchEngine = searchEngine;
		this.resultsTemplateHtml = servletCommon.mustacheTemplate("searchresults.html");
		this.resultsTemplateTxt = servletCommon.mustacheTemplate("searchresults-txt.html");
	}

	@SuppressWarnings("resource")
	@SuppressFBWarnings(value = "REC_CATCH_EXCEPTION")
	@Override
	protected void doGet(final HttpServletRequest req, final HttpServletResponse resp) throws ServletException, IOException {
		final GenTimer genTimer = new GenTimer();

		final SearchPath searchPath = RequestPaths.parseSearchPath(req.getPathInfo());
		if (searchPath.file.length() > 0) {
			this.contentServlet.service(req, resp);
			return;
		}

		genTimer.startSection("pre");
		final String query = queryFromReq(req, searchPath);
		final String pathPrefix = Strings.isNullOrEmpty(req.getPathInfo()) ? null : "../";
		final PageScope pageScope = this.servletCommon.pageScope(req, Objects.toString(query, "Search"), pathPrefix, query);
		final StringBuilder debugFooter = new StringBuilder();

		final boolean useTxtFormat;
		final String format = StringUtils.trimToNull(req.getParameter(PARAM_FORMAT));
		if (format == null || FORMAT_HTML.equals(format)) {
			useTxtFormat = false;
		}
		else if (FORMAT_TXT.equals(format)) {
			useTxtFormat = true;
		}
		else {
			ServletCommon.returnStatus(resp, HttpServletResponse.SC_BAD_REQUEST, "Invalid format.");
			return;
		}

		if (!StringUtils.isBlank(query)) {
			final User user = ReqAttr.USER.get(req);
			final String upnpQuery = String.format("(dc:title contains \"%s\")", query);

			try {
				final List<ContentItem> results;
				final List<TagFrequency> tagResults;
				final Integer offset;
				final int nextLimit;
				final int nextOffset;
				if (this.mediaDb != null) {
					genTimer.startSection("auth");
					final Set<BigInteger> authIds = this.contentTree.getAuthSet().authIdsForUser(user);
					final Set<String> authTags = user != null ? user.getAuthTags() : null;

					genTimer.startSection("setup");
					final Integer limit = ServletCommon.readIntParamWithDefault(req, resp, PARAM_PAGE_LIMIT, MAX_RESULTS, i -> i > 0);
					if (limit == null) return;
					offset = ServletCommon.readIntParamWithDefault(req, resp, PARAM_PAGE_OFFSET, 0, i -> i >= 0);
					if (offset == null) return;

					final DbSearch idsQuery = DbSearchParser.INSTANCE.parseSearch(query, authIds, authTags, RESULT_SORT_ORDER);
					genTimer.startSection("query");
					final List<String> ids = idsQuery.execute(this.mediaDb, limit, offset);
					debugFooter.append(idsQuery).append("\n");

					genTimer.startSection("ids");
					results = this.contentTree.getItemsForIds(ids, user);
					nextLimit = limit;
					nextOffset = ids.size() >= limit ? offset + limit : 0;

					genTimer.startSection("tags");
					tagResults = this.dbCache.searchTopTags(authIds, query);
				}
				else {
					genTimer.startSection("query");
					final ContentNode rootNode = this.contentTree.getNode(ContentGroup.ROOT.getId());
					results = this.searchEngine.search(rootNode, upnpQuery, MAX_RESULTS, user);
					offset = null;
					nextLimit = MAX_RESULTS;  // Not implemented.
					nextOffset = 0;
					tagResults = Collections.emptyList();
				}

				genTimer.startSection("page");
				final SearchResultsScope resultsScope = new SearchResultsScope(pageScope);
				final String linkQuery = "?" + PARAM_QUERY + "=" + StringEscapeUtils.escapeHtml4(UrlEscapers.urlFormParameterEscaper().escape(query));
				final String nextPagePath = nextOffset > 0
						? linkQuery + "&" + PARAM_PAGE_LIMIT + "=" + nextLimit + "&" + PARAM_PAGE_OFFSET + "=" + nextOffset
						: null;
				final ResultGroupScope resultGroup = resultsScope.addResultGroup("Local items: " + results.size(), nextPagePath);
				DirServlet.addTagFrequenciesToScope(resultGroup, null, tagResults);

				genTimer.startSection("thumbs");
				appendItems(resultGroup, results, linkQuery, offset, !useTxtFormat);

				// Only do remote search if local does not error.
				final String remote = StringUtils.trimToEmpty(req.getParameter(PARAM_REMOTE));
				if (ReqAttr.ALLOW_REMOTE_SEARCH.get(req) && StringUtils.isNotBlank(remote)) {
					genTimer.startSection("remote");

					// TODO Do these all in parallel.
					remoteSearch(upnpQuery, resultsScope);
					rpcSearch(query, resultsScope);

					genTimer.endSection();
				}

				debugFooter.append("gen: ").append(genTimer.summarise()).append("\n");
				pageScope.setDebugfooter(debugFooter.toString());

				if (useTxtFormat) {
					ServletCommon.setTxtContentType(resp);
					this.resultsTemplateTxt.get().execute(resp.getWriter(), new Object[] { pageScope, resultsScope }).flush();
				}
				else {
					ServletCommon.setHtmlContentType(resp);
					this.resultsTemplateHtml.get().execute(resp.getWriter(), new Object[] { pageScope, resultsScope }).flush();
				}
			}
			catch (final Exception e) {
				throw new ServletException("Failed to run query: " + query, e);
			}
		}
	}

	private static String queryFromReq(final HttpServletRequest req, final SearchPath searchPath) {
		final String p = StringUtils.trimToNull(req.getParameter(PARAM_QUERY));
		if (p != null) {
			final String extra = StringUtils.trimToNull(req.getParameter(PARAM_EXTRA_QUERY));
			if (extra != null) {
				return DbSearchSyntax.addBracketsIfNeeded(p) + " " + extra;
			}
			return p;
		}
		return searchPath.query;
	}

	private void appendItems(
			final ResultGroupScope resultGroup,
			final List<ContentItem> items,
			final String linkQuery,
			final Integer offset,
			final boolean useThumbnails) throws IOException {

		int x = 0;
		for (final ContentItem i : items) {
			final String q = offset != null ? linkQuery + "&" + PARAM_PAGE_OFFSET + "=" + (offset + x) : linkQuery;
			final DirPrefs nodePrefs = this.dbCache != null ? this.dbCache.nodePrefs(i.getParentId()) : DirPrefs.DEFAULT;
			resultGroup.addContentItem(i, q, useThumbnails ? this.thumbnailGenerator : null, nodePrefs.videoThumbs);
			x += 1;
		}
	}

	private void rpcSearch(final String query, final SearchResultsScope resultsScope) throws InterruptedException, ExecutionException {
		final Map<RemoteInstance, Future<SearchReply>> futures = new LinkedHashMap<>();
		for (final RemoteInstance ri : this.rpcClient.getRemoteInstances()) {
			final MediaFutureStub stub = this.rpcClient.getMediaFutureStub(ri.getId());

			// TODO set search sort and max_results params!
			final SearchRequest req = SearchRequest.newBuilder().setQuery(query).build();
			final ListenableFuture<SearchReply> f = stub
					.withDeadlineAfter(30, TimeUnit.SECONDS)
					.search(req);
			futures.put(ri, f);
		}

		for (final Entry<RemoteInstance, Future<SearchReply>> a : futures.entrySet()) {
			final SearchReply rep = a.getValue().get();
			final ResultGroupScope resultGroup = resultsScope.addResultGroup(a.getKey().getTarget() + " items: " + rep.getResultCount());
			for (final MediaItem i : rep.getResultList()) {
				final String path = C.REMOTE_CONTENT_PATH_PREFIX + a.getKey().getId() + "/" + i.getId();
				final long fileLength = i.getFileLength();
				final long durationSeconds = TimeUnit.MILLISECONDS.toSeconds(i.getDurationMillis());
				resultGroup.addRemoteItem(
						path,
						i.getTitle(),
						fileLength > 0 ? FileHelper.readableFileSize(fileLength) : null,
						durationSeconds > 0 ? ModelUtil.toTimeString(durationSeconds) : null);
			}
		}
	}

	private void remoteSearch(final String searchCriteria, final SearchResultsScope resultsScope) throws InterruptedException, ExecutionException {
		final Collection<RemoteService> contentDirectoryServices = findAllContentDirectoryServices();
		searchContentDirectories(contentDirectoryServices, searchCriteria, resultsScope);
	}

	private Collection<RemoteService> findAllContentDirectoryServices() {
		final Collection<RemoteService> ret = new ArrayList<>();
		for (final RemoteDevice rd : this.upnpService.getRegistry().getRemoteDevices()) {
			ret.addAll(Arrays.asList(rd.findServices(CONTENT_DIRECTORY_TYPE)));
		}
		return ret;
	}

	private void searchContentDirectories(final Collection<RemoteService> contentDirectoryServices, final String searchCriteria, final SearchResultsScope resultsScope) throws InterruptedException, ExecutionException {
		final Collection<CDSearch> searches = new ArrayList<>();
		final Collection<Future<?>> futures = new ArrayList<>();
		for (final RemoteService cd : contentDirectoryServices) {
			final CDSearch cds = new CDSearch(cd, ROOT_CONTENT_ID, searchCriteria, Search.CAPS_WILDCARD, 0, (long) MAX_RESULTS);
			futures.add(this.upnpService.getControlPoint().execute(cds));
			searches.add(cds);
		}

		for (final Future<?> f : futures) {
			f.get();
		}

		for (final CDSearch s : searches) {
			final String title = s.getService().getDevice().getDetails().getFriendlyName();

			final String err = s.getErr();
			if (StringUtils.isNotBlank(err)) {
				resultsScope.addErrorGroup(title, err);
				continue;
			}

			final List<Item> items = s.getPayload().getItems();
			final ResultGroupScope resultGroup = resultsScope.addResultGroup(title + " items: " + items.size());
			for (final Item item : items) {
				final Res res = biggestRes(item.getResources());
				if (res == null) continue;

				final String size = res.getSize() != null ? FileHelper.readableFileSize(res.getSize()) : null;
				resultGroup.addRemoteItem(res.getValue(), item.getTitle(), size, res.getDuration());
			}
		}
	}

	private static Res biggestRes(final List<Res> resources) {
		Res ret = null;
		for (final Res r : resources) {
			if (ret == null || r.getSize() > ret.getSize()) ret = r;
		}
		return ret;
	}

	private static class CDSearch extends Search {

		private final Service<?, ?> service;
		private final AtomicReference<DIDLContent> payload = new AtomicReference<>();
		private final AtomicReference<String> err = new AtomicReference<>();

		@SuppressFBWarnings(value = "EI_EXPOSE_REP2")
		public CDSearch(final Service<?, ?> service, final String containerId, final String searchCriteria, final String filter, final long firstResult, final Long maxResults, final SortCriterion... orderBy) {
			super(service, containerId, searchCriteria, filter, firstResult, maxResults, orderBy);
			this.service = service;
		}

		public Service<?, ?> getService() {
			return this.service;
		}

		public DIDLContent getPayload() {
			return this.payload.get();
		}

		public String getErr() {
			return this.err.get();
		}

		@Override
		public void failure(final ActionInvocation invocation, final UpnpResponse operation, final String defaultMsg) {
			this.err.set("Failed to search content directory: " + defaultMsg);
		}

		@Override
		public void received(final ActionInvocation<?> invocation, final DIDLContent didl) {
			this.payload.set(didl);
		}

		@Override
		public void updateStatus(final Status status) {
			// Unused.
		}
	}

}
