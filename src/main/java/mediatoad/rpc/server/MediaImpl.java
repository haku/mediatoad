package mediatoad.rpc.server;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.math.BigInteger;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.apache.commons.io.IOUtils;
import org.apache.commons.lang3.StringUtils;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.collect.ImmutableSet;
import com.google.protobuf.ByteString;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import io.prometheus.metrics.core.metrics.Counter;
import mediatoad.C;
import mediatoad.auth.AuthList.AccessType;
import mediatoad.auth.Permission;
import mediatoad.auth.Users.User;
import mediatoad.db.DbCache;
import mediatoad.db.MediaDb;
import mediatoad.db.Playback;
import mediatoad.db.Tag;
import mediatoad.db.TagAutocompleter;
import mediatoad.db.TagFrequency;
import mediatoad.db.WritableMediaDb;
import mediatoad.db.search.DbSearchParser;
import mediatoad.db.search.DbSearchSyntax;
import mediatoad.db.search.SortColumn;
import mediatoad.db.search.SortColumn.SortOrder;
import mediatoad.media.ContentGroup;
import mediatoad.media.ContentItem;
import mediatoad.media.ContentNode;
import mediatoad.media.ContentTree;
import mediatoad.media.StartupTracker;
import mediatoad.rpc.MediaGrpc;
import mediatoad.rpc.MediaToadProto.AboutReply;
import mediatoad.rpc.MediaToadProto.AboutRequest;
import mediatoad.rpc.MediaToadProto.Album;
import mediatoad.rpc.MediaToadProto.ChooseMediaReply;
import mediatoad.rpc.MediaToadProto.ChooseMediaRequest;
import mediatoad.rpc.MediaToadProto.ChooseMethod;
import mediatoad.rpc.MediaToadProto.ExcludedChange;
import mediatoad.rpc.MediaToadProto.FileExistance;
import mediatoad.rpc.MediaToadProto.HasMediaReply;
import mediatoad.rpc.MediaToadProto.HasMediaRequest;
import mediatoad.rpc.MediaToadProto.IsReadyReply;
import mediatoad.rpc.MediaToadProto.IsReadyRequest;
import mediatoad.rpc.MediaToadProto.ListAlbumsReply;
import mediatoad.rpc.MediaToadProto.ListAlbumsRequest;
import mediatoad.rpc.MediaToadProto.ListNodeReply;
import mediatoad.rpc.MediaToadProto.ListNodeRequest;
import mediatoad.rpc.MediaToadProto.MediaItem;
import mediatoad.rpc.MediaToadProto.MediaNode;
import mediatoad.rpc.MediaToadProto.MediaTag;
import mediatoad.rpc.MediaToadProto.MediaTag.Builder;
import mediatoad.rpc.MediaToadProto.Range;
import mediatoad.rpc.MediaToadProto.ReadMediaReply;
import mediatoad.rpc.MediaToadProto.ReadMediaRequest;
import mediatoad.rpc.MediaToadProto.RecordPlaybackReply;
import mediatoad.rpc.MediaToadProto.RecordPlaybackRequest;
import mediatoad.rpc.MediaToadProto.SearchReply;
import mediatoad.rpc.MediaToadProto.SearchRequest;
import mediatoad.rpc.MediaToadProto.SearchTagsReply;
import mediatoad.rpc.MediaToadProto.SearchTagsRequest;
import mediatoad.rpc.MediaToadProto.SortBy;
import mediatoad.rpc.MediaToadProto.SortDirection;
import mediatoad.rpc.MediaToadProto.SortField;
import mediatoad.rpc.MediaToadProto.TagAction;
import mediatoad.rpc.MediaToadProto.TagAndCount;
import mediatoad.rpc.MediaToadProto.TagChange;
import mediatoad.rpc.MediaToadProto.TopTagsReply;
import mediatoad.rpc.MediaToadProto.TopTagsRequest;
import mediatoad.rpc.MediaToadProto.UpdateExcludedReply;
import mediatoad.rpc.MediaToadProto.UpdateExcludedRequest;
import mediatoad.rpc.MediaToadProto.UpdateTagsReply;
import mediatoad.rpc.MediaToadProto.UpdateTagsRequest;

public class MediaImpl extends MediaGrpc.MediaImplBase {

	private static final int MAX_SEARCH_RESULTS = 1000;
	private static final int MESSAGE_SIZE_BYTES = 256 * 1024;

	private static final Counter CHUNKS_SENT_METRIC = Counter.builder()
			.name("rpc_chunks_sent")
			.help("count of chunks of media file that have been written to the grpc output buffer.")
			.register();

	// to match methods implemented in DbSearchParser.parseSearchForChoose().
	private static final Set<ChooseMethod> SUPPORTED_CHOOSE_METHODS = ImmutableSet.of(
			ChooseMethod.UNSPECIFIED_METHOD, ChooseMethod.RANDOM, ChooseMethod.LESS_RECENT, ChooseMethod.LESS_PLAYED, ChooseMethod.LESS_PLAYED_2);

	private final ContentTree contentTree;
	private final MediaDb mediaDb;
	private final DbCache dbCache;
	private final TagAutocompleter tagAutocompleter;
	private final StartupTracker startupTracker;
	private final DbSearchParser dbSearchParser;

	private final Cache<String, Boolean> recentlyReportedPlaybacks = CacheBuilder.newBuilder()
			.expireAfterWrite(Duration.ofMinutes(15)).build();

	public MediaImpl(
			final ContentTree contentTree,
			final MediaDb mediaDb,
			final DbCache dbCache,
			final TagAutocompleter tagAutocompleter,
			final StartupTracker startupTracker) {
		this(contentTree, mediaDb, dbCache, tagAutocompleter, startupTracker, DbSearchParser.INSTANCE);
	}

	@SuppressFBWarnings(value = "EI_EXPOSE_REP2", justification = "contentTree is supposed to be mutable state.")
	public MediaImpl(
			final ContentTree contentTree,
			final MediaDb mediaDb,
			final DbCache dbCache,
			final TagAutocompleter tagAutocompleter,
			final StartupTracker startupTracker,
			final DbSearchParser dbSearchParser) {
		this.contentTree = contentTree;
		this.mediaDb = mediaDb;
		this.dbCache = dbCache;
		this.tagAutocompleter = tagAutocompleter;
		this.startupTracker = startupTracker;
		this.dbSearchParser = dbSearchParser;
	}

	@Override
	public void isReady(final IsReadyRequest request, final StreamObserver<IsReadyReply> responseObserver) {
		responseObserver.onNext(IsReadyReply.newBuilder()
				.setStartupComplete(this.startupTracker.isReady())
				.build());
		responseObserver.onCompleted();
	}

	@Override
	public void about(final AboutRequest request, final StreamObserver<AboutReply> responseObserver) {
		final AboutReply resp = AboutReply.newBuilder()
				.setName(C.APPNAME)
				.addAllSupportedSortField(EnumMapper.SORT_RPC_TO_MN.keySet())
				.addAllSupportedChooseMethod(SUPPORTED_CHOOSE_METHODS)
				.build();
		responseObserver.onNext(resp);
		responseObserver.onCompleted();
	}

	@Override
	public void hasMedia(final HasMediaRequest request, final StreamObserver<HasMediaReply> responseObserver) {
		final User user = JwtInterceptor.USER_CONTEXT_KEY.get();

		final ContentItem item = getItemCheckingAuth(user, request.getId(), () -> {
			responseObserver.onNext(HasMediaReply.newBuilder().setExistence(FileExistance.UNKNOWN).build());
			responseObserver.onCompleted();
		});

		if (item == null) return;

		final String hash;
		final Playback playback;
		final Collection<Tag> tags;
		try {
			hash = this.mediaDb.getFileHash(item.getId());
			playback = this.mediaDb.getPlayback(item.getId());
			tags = this.mediaDb.getTags(item.getId(), false, false);
		}
		catch (final SQLException e) {
			responseObserver.onError(Status.INTERNAL.withDescription("Failed to read tags from DB.").asRuntimeException());
			return;
		}
		final MediaItem rpcItem = itemToRpcItem(item, hash, playback, tags);

		final HasMediaReply.Builder reply = HasMediaReply.newBuilder()
				.setExistence(FileExistance.EXISTS)
				.setItem(rpcItem);

		responseObserver.onNext(reply.build());
		responseObserver.onCompleted();
	}

	@Override
	public void listNode(final ListNodeRequest request, final StreamObserver<ListNodeReply> responseObserver) {
		final User user = JwtInterceptor.USER_CONTEXT_KEY.get();
		final ContentNode node = getNodeCheckingAuth(user, request.getNodeId(), responseObserver);
		if (node == null) return;

		final String collectionName = request.hasCollectionName() ? request.getCollectionName() : null;

		final ListNodeReply.Builder reply = ListNodeReply.newBuilder();
		reply.setNode(nodeToRpcNode(node));

		if (collectionName != null && ContentGroup.ROOT.getId().equals(node.getId())) {
			for (final ContentNode n : this.contentTree.getCollectionRoots(collectionName)) {
				if (n.isUserAuth(user)) reply.addChild(nodeToRpcNode(n));
			}
		}
		else {
			for (final ContentNode n : node.nodesUserHasAuth(user)) {
				if (collectionName != null && !collectionName.equals(n.getCollection())) continue;
				reply.addChild(nodeToRpcNode(n));
			}
		}

		final List<ContentItem> items = node.itemsUserHasAuth(user);
		final List<String> ids = items.stream().map(i -> i.getId()).collect(Collectors.toList());
		try {
			final Map<String, String> hashes = this.mediaDb.getFileHashes(ids);
			final Map<String, Playback> playbacks = this.mediaDb.getPlayback(ids);
			for (final ContentItem i : items) {
				reply.addItem(itemToRpcItem(
						i,
						hashes.get(i.getId()),
						playbacks.get(i.getId()),
						this.mediaDb.getTags(i.getId(), false, false)));  // TODO batch read tags.
			}
		}
		catch (final SQLException e) {
			responseObserver.onError(Status.INTERNAL.withDescription(e.getMessage()).asRuntimeException());
			return;
		}

		responseObserver.onNext(reply.build());
		responseObserver.onCompleted();
	}

	@Override
	public void listAlbums(final ListAlbumsRequest request, final StreamObserver<ListAlbumsReply> responseObserver) {
		final User user = JwtInterceptor.USER_CONTEXT_KEY.get();

		final ListAlbumsReply.Builder reply = ListAlbumsReply.newBuilder();
		for (final ContentNode n : this.contentTree.getAlbums()) {
			if (!n.isUserAuth(user)) continue;

			final Album.Builder builder = Album.newBuilder()
					.setTitle(n.getTitle())
					.setNodeId(n.getId())
					.setAudioItemCount(n.getItemCount(ContentGroup.AUDIO))
					.setVideoItemCount(n.getItemCount(ContentGroup.VIDEO));

			final ContentItem art = n.getArt();
			if (art != null) builder.setArt(itemToMinimalRpcItem(art));

			reply.addAlbum(builder.build());
		}

		responseObserver.onNext(reply.build());
		responseObserver.onCompleted();
	}

	@Override
	public void readMedia(final ReadMediaRequest request, final StreamObserver<ReadMediaReply> responseObserver) {
		final User user = JwtInterceptor.USER_CONTEXT_KEY.get();

		final ContentItem item = getItemCheckingAuth(user, request.getId(), responseObserver);
		if (item == null) return;

		final File file = item.getFile();
		if (!file.exists() || file.length() < 1) {
			responseObserver.onError(Status.INTERNAL.withDescription("File missing.").asRuntimeException());
			return;
		}

		final List<Range> ranges = request.getRangeList();
		if (ranges.size() > 1) {
			responseObserver.onError(Status.UNIMPLEMENTED.withDescription("Multiple ranges not implemented.").asRuntimeException());
		}
		final Range range = ranges.size() == 1 ? ranges.get(0) : null;
		final long rangeLength = range != null ? range.getLast() - range.getFirst() + 1 : 0L;

		final ServerCallStreamObserver<ReadMediaReply> serverCallStreamObserver = (ServerCallStreamObserver<ReadMediaReply>) responseObserver;
		serverCallStreamObserver.setMessageCompression(false);  // no point trying to compress media files.
		serverCallStreamObserver.setOnReadyThreshold(4 * MESSAGE_SIZE_BYTES); // default is 32kib io.grpc.internal.AbstractStream.TransportState.DEFAULT_ONREADY_THRESHOLD

		try (final BufferedInputStream is = new BufferedInputStream(new FileInputStream(file))) {
			final byte[] buffer = new byte[MESSAGE_SIZE_BYTES];
			boolean first = true;
			long totalRead = 0;
			int toReadLength;
			int wasReadLength;

			if (range != null) IOUtils.skipFully(is, range.getFirst());
			toReadLength = range != null
					? (int) Math.min(rangeLength, MESSAGE_SIZE_BYTES)
					: MESSAGE_SIZE_BYTES;

			// ideally this would be implemented async, but given expected server load is very low this simpler blocking impl will do for now.
			while ((wasReadLength = is.read(buffer, 0, toReadLength)) != -1) {
				// fae suspects this blocking impl is preventing the async deadline set in io.grpc.servlet.ServletAdapter
				// from working, so add our own deadline tracking for safety.
				if (!serverCallStreamObserver.isReady() || serverCallStreamObserver.isCancelled()) {
					final Deadline deadline = Deadline.after(5, TimeUnit.MINUTES);
					while (!serverCallStreamObserver.isReady() && !serverCallStreamObserver.isCancelled() && !deadline.isExpired()) Thread.sleep(100L);
					if (serverCallStreamObserver.isCancelled()) {
						responseObserver.onError(Status.CANCELLED.asRuntimeException());
						return;
					}
					if (deadline.isExpired()) {
						responseObserver.onError(Status.DEADLINE_EXCEEDED.asRuntimeException());
						return;
					}
				}

				final ReadMediaReply.Builder builder = ReadMediaReply.newBuilder().setContent(ByteString.copyFrom(buffer, 0, wasReadLength));
				if (first) {
					builder.setTotalFileLength(file.length());
					builder.setMimeType(item.getFormat().getMime());
					first = false;
				}
				if (range != null) builder.setRangeIndex(0);
				responseObserver.onNext(builder.build());
				CHUNKS_SENT_METRIC.inc();

				if (range != null) {
					totalRead += wasReadLength;
					toReadLength = (int) Math.min(rangeLength - totalRead, MESSAGE_SIZE_BYTES);
					if (toReadLength < 1) break;
				}
			}
			responseObserver.onCompleted();
		}
		catch (final FileNotFoundException e) {
			responseObserver.onError(Status.INTERNAL.withDescription("File missing.").asRuntimeException());
			return;
		}
		catch (final IOException e) {
			responseObserver.onError(Status.INTERNAL.withDescription("File error.").asRuntimeException());
			return;
		}
		catch (final InterruptedException e) {
			// ignore.
		}
	}

	@Override
	public void search(final SearchRequest request, final StreamObserver<SearchReply> responseObserver) {
		final int maxResults = request.getMaxResults() == 0 ? MAX_SEARCH_RESULTS : request.getMaxResults();
		if (maxResults < 1) {
			responseObserver.onError(Status.INVALID_ARGUMENT.withDescription("Invalid max_results.").asRuntimeException());
			return;
		}

		final List<SortOrder> sorts = new ArrayList<>();
		for (final SortBy sb : request.getSortByList()) {
			final SortColumn sc = EnumMapper.SORT_RPC_TO_MN.get(sb.getSortField());
			if (sc == null && sb.getSortField() != SortField.UNSPECIFIED_ORDER) {
				responseObserver.onError(Status.UNIMPLEMENTED.withDescription("Requested sort column not implemented.").asRuntimeException());
				return;
			}
			sorts.add(direction(sc, sb.getDirection()));
		}
		if (sorts.size() < 1) sorts.add(SortColumn.FILE_PATH.asc());

		final User user = JwtInterceptor.USER_CONTEXT_KEY.get();
		final Set<BigInteger> authIds = this.contentTree.getAuthSet().authIdsForUser(user);
		final Set<String> authTags = user != null ? user.getAuthTags() : null;
		final String collectionName = request.hasCollectionName() ? request.getCollectionName() : null;

		final Map<String, List<Tag>> idsToTags;
		final Map<String, Playback> playbacks;
		final Map<String, String> hashes;
		try {
			final int collectionId = this.mediaDb.readIdForCollection(collectionName);
			idsToTags = this.dbSearchParser.parseSearchWithTags(request.getQuery(), authIds, authTags, collectionId, sorts).execute(this.mediaDb, maxResults, 0);
			hashes = this.mediaDb.getFileHashes(idsToTags.keySet());
			playbacks = this.mediaDb.getPlayback(idsToTags.keySet());
		}
		catch (final SQLException e) {
			responseObserver.onError(Status.INVALID_ARGUMENT.withDescription("Failed to run query: " + e).asRuntimeException());
			return;
		}
		final List<ContentItem> results = this.contentTree.getItemsForIds(idsToTags.keySet(), user);

		final SearchReply.Builder ret = SearchReply.newBuilder();
		for (final ContentItem i : results) {
			ret.addResult(itemToRpcItem(
					i,
					hashes.get(i.getId()),
					playbacks.get(i.getId()),
					idsToTags.get(i.getId())));
		}
		responseObserver.onNext(ret.build());
		responseObserver.onCompleted();
	}

	@Override
	public void chooseMedia(final ChooseMediaRequest request, final StreamObserver<ChooseMediaReply> responseObserver) {
		if (!SUPPORTED_CHOOSE_METHODS.contains(request.getMethod())) {
			responseObserver.onError(Status.UNIMPLEMENTED.withDescription("Method not supported.").asRuntimeException());
			return;
		}

		final User user = JwtInterceptor.USER_CONTEXT_KEY.get();
		final Set<BigInteger> authIds = this.contentTree.getAuthSet().authIdsForUser(user);
		final String collectionName = request.hasCollectionName() ? request.getCollectionName() : null;

		String query = request.getQuery();
		if (request.hasNodeId()) {
			final ContentNode node = getNodeCheckingAuth(user, request.getNodeId(), responseObserver);
			if (node == null) return;
			if (node.getFile() != null) {
				query = String.format("( %s ) AND %s", query, DbSearchSyntax.makePathSearch(node.getFile()));
			}
		}

		final List<String> ids;
		try {
			final int collectionId = this.mediaDb.readIdForCollection(collectionName);
			ids = this.dbSearchParser.parseSearchForChoose(query, authIds, collectionId, request.getMethod()).execute(this.mediaDb, request.getCount(), 0);
		}
		catch (final SQLException e) {
			responseObserver.onError(Status.INVALID_ARGUMENT.withDescription("Failed to run query: " + e).asRuntimeException());
			return;
		}

		final List<ContentItem> results = this.contentTree.getItemsForIds(ids, user);

		final ChooseMediaReply.Builder ret = ChooseMediaReply.newBuilder();
		try {
			final Map<String, String> hashes = this.mediaDb.getFileHashes(ids);
			final Map<String, Playback> playbacks = this.mediaDb.getPlayback(ids);
			for (final ContentItem i : results) {
				ret.addItem(itemToRpcItem(
						i,
						hashes.get(i.getId()),
						playbacks.get(i.getId()),
						this.mediaDb.getTags(i.getId(), false, false)));
			}
		}
		catch (final SQLException e) {
			responseObserver.onError(Status.INTERNAL.withDescription(e.getMessage()).asRuntimeException());
			return;
		}

		responseObserver.onNext(ret.build());
		responseObserver.onCompleted();
	}

	@Override
	public void recordPlayback(final RecordPlaybackRequest request, final StreamObserver<RecordPlaybackReply> responseObserver) {
		if (this.recentlyReportedPlaybacks.getIfPresent(request.getId()) != null) {
			responseObserver.onError(Status.ALREADY_EXISTS.withDescription("playback already reported recently.").asRuntimeException());
			return;
		}

		final long millisAgo = System.currentTimeMillis() - request.getStartTimeMillis();
		if (millisAgo > TimeUnit.HOURS.toMillis(24)) {
			responseObserver.onError(Status.INVALID_ARGUMENT.withDescription("start_time_millis more than 24h ago.").asRuntimeException());
			return;
		}
		else if (millisAgo < 0) {
			responseObserver.onError(Status.INVALID_ARGUMENT.withDescription("start_time_millis is in the future.").asRuntimeException());
			return;
		}

		final User user = JwtInterceptor.USER_CONTEXT_KEY.get();

		final ContentItem item = getItemCheckingAuth(user, request.getId(), responseObserver);
		if (item == null) return;

		try (final WritableMediaDb w = this.mediaDb.getWritable()) {
			w.recordPlayback(request.getId(), request.getStartTimeMillis(), request.getCompleted());
			w.commit();
		}
		catch (final IOException | SQLException e) {
			responseObserver.onError(Status.INTERNAL.withDescription(e.getMessage()).asRuntimeException());
			return;
		}

		responseObserver.onNext(RecordPlaybackReply.newBuilder().build());
		responseObserver.onCompleted();

		this.recentlyReportedPlaybacks.put(request.getId(), Boolean.TRUE);
	}

	@Override
	public void updateTags(final UpdateTagsRequest request, final StreamObserver<UpdateTagsReply> responseObserver) {
		final User user = JwtInterceptor.USER_CONTEXT_KEY.get();
		if (user == null || !user.hasPermission(Permission.EDITTAGS)) {
			responseObserver.onError(Status.PERMISSION_DENIED.withDescription("Not permitted.").asRuntimeException());
			return;
		}

		if (request.getChangeCount() > 100) {
			responseObserver.onError(Status.INVALID_ARGUMENT.withDescription("too many changes in one request.").asRuntimeException());
			return;
		}
		for (final TagChange change : request.getChangeList()) {
			if (StringUtils.isBlank(change.getId())) {
				responseObserver.onError(Status.INVALID_ARGUMENT.withDescription("missing id.").asRuntimeException());
				return;
			}
			if (change.getAction() != TagAction.ADD && change.getAction() != TagAction.REMOVE) {
				responseObserver.onError(Status.INVALID_ARGUMENT.withDescription("unsupported action.").asRuntimeException());
				return;
			}
			if (change.getTagCount() < 1) {
				responseObserver.onError(Status.INVALID_ARGUMENT.withDescription("empty tag list.").asRuntimeException());
				return;
			}
			for (final MediaTag tag : change.getTagList()) {
				if (StringUtils.isBlank(tag.getTag())) {
					responseObserver.onError(Status.INVALID_ARGUMENT.withDescription("missing tag.").asRuntimeException());
					return;
				}
				if (StringUtils.containsWhitespace(tag.getCls())) {
					responseObserver.onError(Status.INVALID_ARGUMENT.withDescription("cls must not contain whitespace.").asRuntimeException());
					return;
				}
			}
		}

		// check items exist and user had access.
		for (final TagChange change : request.getChangeList()) {
			final ContentItem item = getItemCheckingAuth(user, change.getId(), responseObserver, (node) ->
					!node.hasAuthList()
					|| node.getAuthList().getAccessType() == AccessType.DEFAULT_ALL_USERS
					|| node.isUserAuthWithPermission(user, Permission.EDITTAGS));
			if (item == null) return;
		}

		final long now = System.currentTimeMillis();
		try (final WritableMediaDb w = this.mediaDb.getWritable()) {
			for (final TagChange change : request.getChangeList()) {
				switch (change.getAction()) {
				case ADD:
					for (final MediaTag t : change.getTagList()) {
						w.addTag(change.getId(), t.getTag(), t.getCls(), now);
					}
					break;
				case REMOVE:
					for (final MediaTag t : change.getTagList()) {
						w.setTagModifiedAndDeleted(change.getId(), t.getTag(), t.getCls(), true, now);
					}
					break;
				default:
					throw new IllegalStateException();
				}
			}
			w.commit();
		}
		catch (final IOException | SQLException e) {
			responseObserver.onError(Status.INTERNAL.withDescription(e.getMessage()).asRuntimeException());
			return;
		}

		for (final TagChange change : request.getChangeList()) {
			final int delta;
			switch (change.getAction()) {
			case ADD:
				delta = 1;
				break;
			case REMOVE:
				delta = -1;
				break;
			default:
				throw new IllegalStateException();
			}
			for (final MediaTag t : change.getTagList()) {
				this.tagAutocompleter.changeTagCount(t.getTag(), delta);
			}
		}

		responseObserver.onNext(UpdateTagsReply.newBuilder().build());
		responseObserver.onCompleted();

		// TODO update autocomplete
	}

	@Override
	public void updateExcluded(final UpdateExcludedRequest request, final StreamObserver<UpdateExcludedReply> responseObserver) {
		// TODO make updating excluded its own permission?
		final User user = JwtInterceptor.USER_CONTEXT_KEY.get();
		if (user == null || !user.hasPermission(Permission.EDITTAGS)) {
			responseObserver.onError(Status.PERMISSION_DENIED.withDescription("Not permitted.").asRuntimeException());
			return;
		}

		if (request.getChangeCount() > 100) {
			responseObserver.onError(Status.INVALID_ARGUMENT.withDescription("too many changes in one request.").asRuntimeException());
			return;
		}
		for (final ExcludedChange change : request.getChangeList()) {
			if (StringUtils.isBlank(change.getId())) {
				responseObserver.onError(Status.INVALID_ARGUMENT.withDescription("missing id.").asRuntimeException());
				return;
			}
		}

		// check items exist and user had access.
		for (final ExcludedChange change : request.getChangeList()) {
			final ContentItem item = getItemCheckingAuth(user, change.getId(), responseObserver, (node) ->
					!node.hasAuthList()
					|| node.getAuthList().getAccessType() == AccessType.DEFAULT_ALL_USERS
					|| node.isUserAuthWithPermission(user, Permission.EDITTAGS));
			if (item == null) return;
		}

		try (final WritableMediaDb w = this.mediaDb.getWritable()) {
			for (final ExcludedChange change : request.getChangeList()) {
				w.setFileExcluded(change.getId(), change.getExcluded(), System.currentTimeMillis(), false);
			}
			w.commit();
		}
		catch (final IOException | SQLException e) {
			responseObserver.onError(Status.INTERNAL.withDescription(e.getMessage()).asRuntimeException());
			return;
		}

		responseObserver.onNext(UpdateExcludedReply.newBuilder().build());
		responseObserver.onCompleted();
	}

	@Override
	public void topTags(final TopTagsRequest request, final StreamObserver<TopTagsReply> responseObserver) {
		final User user = JwtInterceptor.USER_CONTEXT_KEY.get();

		final String pathPrefix;
		if (request.hasNodeId()) {
			final ContentNode node = getNodeCheckingAuth(user, request.getNodeId(), responseObserver);
			if (node == null) return;

			final File dir = node.getFile();
			pathPrefix = dir != null ? dir.getAbsolutePath() : null;
			if (pathPrefix == null && !ContentGroup.ROOT.getId().equals(node.getId())) {
				responseObserver.onError(Status.INVALID_ARGUMENT.withDescription("Invalid node choice.").asRuntimeException());
				return;
			}
		}
		else {
			pathPrefix = null;
		}

		final Set<BigInteger> authIds = this.contentTree.getAuthSet().authIdsForUser(user);
		final String collectionName = request.hasCollectionName() ? request.getCollectionName() : null;

		final List<TagFrequency> results;
		try {
			final int collectionId = this.mediaDb.readIdForCollection(collectionName);
			final long remainingMillis = Context.current().getDeadline().timeRemaining(TimeUnit.MILLISECONDS);
			results = this.dbCache.dirTopTags(authIds, pathPrefix, collectionId, remainingMillis);
		}
		catch (final SQLException e) {
			responseObserver.onError(Status.INTERNAL.withDescription("Failed to read tags from DB.").asRuntimeException());
			return;
		}

		if (results == null) {
			responseObserver.onError(Status.DEADLINE_EXCEEDED.withDescription("Deadline exceeded waiting for query.").asRuntimeException());
			return;
		}

		final TopTagsReply ret = TopTagsReply.newBuilder()
				.addAllTag(tagFrequenciesToRpc(results))
				.build();
		responseObserver.onNext(ret);
		responseObserver.onCompleted();
	}

	@Override
	public void searchTags(final SearchTagsRequest request, final StreamObserver<SearchTagsReply> responseObserver) {
		final List<TagFrequency> results;
		switch (request.getMode()) {
		default:
		case TAG_STARTS_WITH:
			results = this.tagAutocompleter.suggestTags(request.getQuery());
			break;
		case TAG_CONTAINS:
			results = this.tagAutocompleter.suggestFragments(request.getQuery());
			break;
		}

		final SearchTagsReply ret = SearchTagsReply.newBuilder()
				.addAllTag(tagFrequenciesToRpc(results))
				.build();
		responseObserver.onNext(ret);
		responseObserver.onCompleted();
	}

	private static List<TagAndCount> tagFrequenciesToRpc(final List<TagFrequency> tags) {
		return tags.stream().map(t -> tagFrequencyToRpc(t)).collect(Collectors.toList());
	}

	private static TagAndCount tagFrequencyToRpc(final TagFrequency tag) {
		final Builder builder = MediaTag.newBuilder().setTag(tag.getTag());
		if (tag.getCls() != null) builder.setCls(tag.getCls());
		return TagAndCount.newBuilder()
				.setTag(builder.build())
				.setCount(tag.getCount())
				.build();
	}

	private ContentNode getNodeCheckingAuth(final User user, final String nodeId, final StreamObserver<?> responseObserver) {
		final ContentNode node = this.contentTree.getNode(nodeId);
		if (node == null || !node.isUserAuth(user)) {
			responseObserver.onError(Status.NOT_FOUND.withDescription("Not found.").asRuntimeException());
			return null;
		}
		return node;
	}

	private ContentItem getItemCheckingAuth(final User user, final String itemId, final StreamObserver<?> responseObserver) {
		return getItemCheckingAuth(user, itemId, responseObserver, null);
	}

	private ContentItem getItemCheckingAuth(
			final User user,
			final String itemId,
			final StreamObserver<?> responseObserver,
			final Function<ContentNode, Boolean> nodeCheck) {
		return getItemCheckingAuth(user, itemId, () -> {
			responseObserver.onError(Status.NOT_FOUND.withDescription("Not found.").asRuntimeException());
		}, nodeCheck, () -> {
			responseObserver.onError(Status.PERMISSION_DENIED.withDescription("Not permitted.").asRuntimeException());
		});
	}

	private ContentItem getItemCheckingAuth(final User user, final String itemId, final Runnable onNotFound) {
		return getItemCheckingAuth(user, itemId, onNotFound, null, null);
	}

	/**
	 * if response is null then error has already been returned to caller.
	 */
	private ContentItem getItemCheckingAuth(
			final User user,
			final String itemId,
			final Runnable onNotFound,
			final Function<ContentNode, Boolean> nodeCheck,
			final Runnable onNotPermission) {
		final ContentItem item = this.contentTree.getItem(itemId);
		if (item == null) {
			onNotFound.run();
			return null;
		}

		final ContentNode node = this.contentTree.getNode(item.getParentId());
		if (node == null || (!node.isUserAuth(user) && !item.isUserAuth(user))) {
			onNotFound.run();
			return null;
		}

		if (nodeCheck != null && !nodeCheck.apply(node)) {
			onNotPermission.run();
			return null;
		}

		return item;
	}

	private static SortOrder direction(final SortColumn order, final SortDirection direction) {
		switch (direction) {
		case UNSPECIFIED_DIRECTION:
		case ASC:
			return order.asc();
		case DESC:
			return order.desc();
		default:
			throw new IllegalArgumentException();
		}
	}

	private static MediaNode nodeToRpcNode(final ContentNode node) {
		final MediaNode.Builder ret = MediaNode.newBuilder()
				.setId(node.getId())
				.setTitle(node.getTitle())
				.setParentId(node.getParentId());

		final ContentItem art = node.getArt();
		if (art != null) ret.setArt(itemToMinimalRpcItem(art));

		return ret.build();
	}

	private static MediaItem itemToRpcItem(final ContentItem item, final String sha1, final Playback playback, final Collection<Tag> tags) {
		final MediaItem.Builder builder = MediaItem.newBuilder()
				.setId(item.getId())
				.setTitle(item.getTitle())
				.setMimeType(item.getFormat().getMime())
				.setFileLength(item.getFileLength())
				.setFileCreatedMillis(item.getCreatedMillis())
				.setFileModifiedMillis(item.getModifiedMillis())
				.setSha1(StringUtils.leftPad(sha1, 40, '0'))
				.setDurationMillis(item.getDurationMillis())
				.setExcluded(playback != null ? playback.isExcluded() : false);

		final ContentItem art = item.getArt();
		if (art != null) builder.setArt(itemToMinimalRpcItem(art));

		if (playback != null) {
			if (playback.getAddedMillis() > 0L) builder.setAddedMillis(playback.getAddedMillis());
			if (playback.getLastPlayedMillis() > 0L) builder.setLastPlayedMillis(playback.getLastPlayedMillis());
			builder.setStartCount(playback.getStartCount())
					.setCompleteCount(playback.getCompleteCount());
		}

		if (tags != null) {
			for (final Tag t : tags) {
				builder.addTag(MediaTag.newBuilder()
						.setTag(t.getTag())
						.setCls(t.getCls())
						.setModifiedMillis(t.getModified())
						.build());
			}
		}

		return builder.build();
	}

	private static MediaItem itemToMinimalRpcItem(final ContentItem item) {
		return MediaItem.newBuilder()
				.setId(item.getId())
				.setMimeType(item.getFormat().getMime())
				.setFileLength(item.getFileLength())
				.build();
	}

}
