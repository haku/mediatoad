package mediatoad.rpc.server;

import static java.util.Arrays.asList;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.apache.commons.io.FileUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;

import io.grpc.Context;
import io.grpc.Context.CancellableContext;
import io.grpc.Status.Code;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import io.prometheus.metrics.model.snapshots.Labels;
import mediatoad.MetricAssert;
import mediatoad.auth.AuthList;
import mediatoad.auth.FakeAuth;
import mediatoad.auth.Permission;
import mediatoad.auth.Users.User;
import mediatoad.db.DbCache;
import mediatoad.db.FileData;
import mediatoad.db.MediaDb;
import mediatoad.db.MockMediaMetadataStore;
import mediatoad.db.Playback;
import mediatoad.db.Tag;
import mediatoad.db.TagAutocompleter;
import mediatoad.db.TagFrequency;
import mediatoad.db.WritableMediaDb;
import mediatoad.db.search.DbSearchParser;
import mediatoad.db.search.DbSearchParser.DbSearch;
import mediatoad.media.ContentItem;
import mediatoad.media.ContentNode;
import mediatoad.media.ContentTree;
import mediatoad.media.MediaFormat;
import mediatoad.media.MockContent;
import mediatoad.media.StartupTracker;
import mediatoad.rpc.MediaToadProto.Album;
import mediatoad.rpc.MediaToadProto.ChooseMediaReply;
import mediatoad.rpc.MediaToadProto.ChooseMediaRequest;
import mediatoad.rpc.MediaToadProto.ChooseMethod;
import mediatoad.rpc.MediaToadProto.ExcludedChange;
import mediatoad.rpc.MediaToadProto.FileExistance;
import mediatoad.rpc.MediaToadProto.HasMediaReply;
import mediatoad.rpc.MediaToadProto.HasMediaRequest;
import mediatoad.rpc.MediaToadProto.ListAlbumsReply;
import mediatoad.rpc.MediaToadProto.ListAlbumsRequest;
import mediatoad.rpc.MediaToadProto.ListNodeReply;
import mediatoad.rpc.MediaToadProto.ListNodeRequest;
import mediatoad.rpc.MediaToadProto.MediaItem;
import mediatoad.rpc.MediaToadProto.MediaNode;
import mediatoad.rpc.MediaToadProto.MediaTag;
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
import mediatoad.rpc.MediaToadProto.SortField;
import mediatoad.rpc.MediaToadProto.TagAction;
import mediatoad.rpc.MediaToadProto.TagAndCount;
import mediatoad.rpc.MediaToadProto.TagChange;
import mediatoad.rpc.MediaToadProto.TagSearchMode;
import mediatoad.rpc.MediaToadProto.TopTagsReply;
import mediatoad.rpc.MediaToadProto.TopTagsRequest;
import mediatoad.rpc.MediaToadProto.UpdateExcludedReply;
import mediatoad.rpc.MediaToadProto.UpdateExcludedRequest;
import mediatoad.rpc.MediaToadProto.UpdateTagsReply;
import mediatoad.rpc.MediaToadProto.UpdateTagsRequest;

public class MediaImplTest {

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	private ContentTree contentTree;
	private MediaDb mediaDb;
	private WritableMediaDb writableMediaDb;
	private DbCache dbCache;
	private TagAutocompleter tagAutocompleter;
	private StartupTracker startupTracker;
	private DbSearchParser dbSearchParser;

	private MediaImpl undertest;
	private MetricAssert metricAssert;

	private User user;
	private Context ctxWithUser;
	private ScheduledExecutorService schEx;

	@SuppressWarnings("resource")
	@Before
	public void before() throws Exception {
		this.contentTree = new ContentTree(false);
		this.mediaDb = mock(MediaDb.class);
		this.writableMediaDb = mock(WritableMediaDb.class);
		when(this.mediaDb.getWritable()).thenReturn(this.writableMediaDb);
		this.dbCache = mock(DbCache.class);
		this.tagAutocompleter = mock(TagAutocompleter.class);
		this.startupTracker = mock();
		this.dbSearchParser = mock();
		this.undertest = new MediaImpl(this.contentTree, this.mediaDb, this.dbCache, this.tagAutocompleter, this.startupTracker, this.dbSearchParser);
		this.metricAssert = new MetricAssert();

		this.user = FakeAuth.user();
		this.ctxWithUser = Context.current().withValue(JwtInterceptor.USER_CONTEXT_KEY, this.user);
		this.schEx = Executors.newSingleThreadScheduledExecutor();
	}

	@After
	public void after() {
		this.schEx.shutdownNow();
	}

	private MockContent setupFakeContent() {
		return new MockContent(this.contentTree, this.tmp);
	}

	private MockMediaMetadataStore setupFakeDb() throws SQLException {
		final MockMediaMetadataStore mockMediaMetadataStore = MockMediaMetadataStore.withMockExSvc(this.tmp);
		this.mediaDb = mockMediaMetadataStore.getMediaDb();
		this.undertest = new MediaImpl(this.contentTree, this.mediaDb, this.dbCache, this.tagAutocompleter, this.startupTracker);
		return mockMediaMetadataStore;
	}

	// TODO test other methods!

	@SuppressWarnings("unchecked")
	@Test
	public void itListsNode() throws Exception {
		final ContentItem item = mockItem("itemid", "parent");
		when(this.mediaDb.getFileHashes(Collections.singletonList("itemid"))).thenReturn(ImmutableMap.of("itemid", "f00b44"));
		when(this.mediaDb.getTags("itemid", false, false)).thenReturn(asList(new Tag("foo", "cls", 1234567890L, false)));
		when(this.mediaDb.getPlayback(Collections.singletonList("itemid"))).thenReturn(ImmutableMap.of("itemid", new Playback(1231231230000L, 1234567890000L, 4, 3, true)));

		final ContentNode nodeRoot = mockNode("nodeid");
		when(nodeRoot.itemsUserHasAuth(this.user)).thenReturn(Collections.singletonList(item));

		final ContentNode node1 = mockNode("node1", nodeRoot.getId());
		when(node1.itemsUserHasAuth(this.user)).thenReturn(Collections.singletonList(item));

		final ContentNode node2 = mockNode("node2", nodeRoot.getId(), "A Collection");
		when(node2.itemsUserHasAuth(this.user)).thenReturn(Collections.singletonList(item));

		when(nodeRoot.nodesUserHasAuth(this.user)).thenReturn(List.of(node1, node2));

		final ListNodeReply expected0 = ListNodeReply.newBuilder()
				.setNode(MediaNode.newBuilder()
						.setId("0")
						.setTitle("Root")
						.setParentId("-1")
						.build())
				.addChild(MediaNode.newBuilder()
						.setId("nodeid")
						.setTitle("title for nodeid")
						.setParentId("0")
						.build())
				.build();

		final StreamObserver<ListNodeReply> respObs = mock(ServerCallStreamObserver.class);
		this.ctxWithUser.run(() -> this.undertest.listNode(ListNodeRequest.newBuilder().setNodeId("0").build(), respObs));
		verify(respObs).onNext(expected0);
		verify(respObs).onCompleted();

		final ListNodeReply expected0Col = ListNodeReply.newBuilder()
				.setNode(expected0.getNode())
				.addChild(MediaNode.newBuilder()
						.setId("node2")
						.setTitle("title for node2")
						.setParentId("nodeid")
						.build())
				.build();

		reset(respObs);
		this.ctxWithUser.run(() -> this.undertest.listNode(ListNodeRequest.newBuilder().setNodeId("0").setCollectionName("A Collection").build(), respObs));
		verify(respObs).onNext(expected0Col);
		verify(respObs).onCompleted();

		final ListNodeReply expected1 = ListNodeReply.newBuilder()
				.setNode(MediaNode.newBuilder()
						.setId("nodeid")
						.setTitle("title for nodeid")
						.setParentId("0")
						.build())
				.addChild(MediaNode.newBuilder()
						.setId("node1")
						.setTitle("title for node1")
						.setParentId("nodeid")
						.build())
				.addChild(MediaNode.newBuilder()
						.setId("node2")
						.setTitle("title for node2")
						.setParentId("nodeid")
						.build())
				.addItem(MediaItem.newBuilder()
						.setId("itemid")
						.setTitle("title for itemid")
						.setMimeType("image/jpeg")
						.setFileLength(13L)
						.setDurationMillis(0)
						.setExcluded(true)
						.setSha1("0000000000000000000000000000000000f00b44")
						.setFileCreatedMillis(0)
						.setFileModifiedMillis(0)
						.addTag(MediaTag.newBuilder().setTag("foo").setCls("cls").setModifiedMillis(1234567890L).build())
						.setAddedMillis(1231231230000L)
						.setLastPlayedMillis(1234567890000L)
						.setStartCount(4)
						.setCompleteCount(3)
						.build())
				.build();

		reset(respObs);
		this.ctxWithUser.run(() -> this.undertest.listNode(ListNodeRequest.newBuilder().setNodeId("nodeid").build(), respObs));
		verify(respObs).onNext(expected1);
		verify(respObs).onCompleted();

		final ListNodeReply expected1Col = ListNodeReply.newBuilder()
				.setNode(expected1.getNode())
				.addChild(expected1.getChild(1))
				.addItem(expected1.getItem(0))
				.build();

		reset(respObs);
		this.ctxWithUser.run(() -> this.undertest.listNode(ListNodeRequest.newBuilder().setNodeId("nodeid").setCollectionName("A Collection").build(), respObs));
		verify(respObs).onNext(expected1Col);
		verify(respObs).onCompleted();
	}

	@Test
	public void itListsAlbums() throws Exception {
		final ContentNode nodeRoot = mockNode("root");
		final ContentNode n1 = mockNode("n1", nodeRoot.getId(), true);
		final ContentItem art = mockItem("art1", n1.getId());
		when(n1.getArt()).thenReturn(art);

		final ListAlbumsReply expected = ListAlbumsReply.newBuilder()
				.addAlbum(Album.newBuilder()
						.setTitle("title for n1")
						.setNodeId("n1")
						.setArt(MediaItem.newBuilder()
								.setId("art1")
								.setMimeType("image/jpeg")
								.setFileLength(13L)
								.build())
						.build())
				.build();

		final StreamObserver<ListAlbumsReply> respObs = mock(ServerCallStreamObserver.class);
		this.ctxWithUser.run(() -> this.undertest.listAlbums(ListAlbumsRequest.newBuilder().build(), respObs));
		verify(respObs).onNext(expected);
		verify(respObs).onCompleted();
	}

	@Test
	public void itSearches() throws Exception {
		final MockMediaMetadataStore mockMediaMetadataStore = setupFakeDb();
		final long time = mockMediaMetadataStore.getNowMillis();

		final String fileContent = "9";  // needs to make a sha1 with leading zeros.
		final String name = "thing 0";
		final String tag = "foo";
		final String id = mockMediaMetadataStore.addFileWithNameAndSuffexAndTagsAndContent(name, ".mp3", fileContent.getBytes(StandardCharsets.UTF_8), tag);
		try (final WritableMediaDb w = this.mediaDb.getWritable()) {
			w.setAddedIfOlder(id, 1231231230000L);
			w.setFileExcluded(id, true, System.currentTimeMillis(), true);
			w.addTag(id, "other", "class1", time);
			w.commit();
		}
		final File file = new File(this.mediaDb.getFilePathForId(id));
		final ContentItem item = new ContentItem(id, "0", name, file, MediaFormat.MP3);
		item.setCreatedMillis(123456789000L);
		item.setModifiedMillis(123456799000L);
		this.contentTree.addItem(item);

		final StreamObserver<SearchReply> respObs = mock(ServerCallStreamObserver.class);
		this.undertest.search(SearchRequest.newBuilder().setQuery("t=foo").build(), respObs);

		verify(respObs).onNext(SearchReply.newBuilder()
				.addResult(MediaItem.newBuilder()
						.setId(id)
						.setTitle(name)
						.setMimeType("audio/mpeg")
						.setFileLength(file.length())
						.setDurationMillis(0L)
						.setFileCreatedMillis(123456789000L)
						.setFileModifiedMillis(123456799000L)
						.setSha1("0ade7c2cf97f75d009975f4d720d1fa6c19f4897")
						.setStartCount(0)
						.setCompleteCount(0)
						.setAddedMillis(1231231230000L)
						.setExcluded(true)
						.addTag(MediaTag.newBuilder()
								.setTag("foo")
								.setModifiedMillis(time)
								.build())
						.addTag(MediaTag.newBuilder()
								.setTag("other")
								.setCls("class1")
								.setModifiedMillis(time)
								.build())
						.build())
				.build());
		verify(respObs).onCompleted();
	}

	@Test
	public void itMapsSearchSortColumns() throws Exception {
		setupFakeDb();

		for (final SortField sf : EnumMapper.SORT_RPC_TO_MN.keySet()) {
			final StreamObserver<SearchReply> respObs = mock(ServerCallStreamObserver.class);
			this.undertest.search(SearchRequest.newBuilder().setQuery("t=foo").addSortBy(SortBy.newBuilder().setSortField(sf).build()).build(), respObs);

			// TODO come up with a way to actually assert what sort was passed to DbSearchParser.
			verify(respObs).onNext(SearchReply.newBuilder().build());
		}
	}

	@Test
	public void itChoosesMedia() throws Exception {
		final DbSearch parsed = mock();
		when(this.dbSearchParser.parseSearchForChoose(anyString(), nullable(Set.class), anyInt(), any())).thenReturn(parsed);
		when(parsed.execute(eq(this.mediaDb), anyInt(), eq(0))).thenReturn(List.of("itemid"));

		final ContentNode node = mockNode("nodeid");
		when(node.getFile()).thenReturn(new File("/foo/bar/bat"));

		final StreamObserver<ChooseMediaReply> respObs = mock();
		final InOrder o = inOrder(this.dbSearchParser, respObs);

		this.undertest.chooseMedia(ChooseMediaRequest.newBuilder().setMethod(ChooseMethod.LESS_PLAYED_2).build(), respObs);
		o.verify(this.dbSearchParser).parseSearchForChoose("", null, 0, ChooseMethod.LESS_PLAYED_2);

		this.ctxWithUser.run(() -> this.undertest.chooseMedia(ChooseMediaRequest.newBuilder()
				.setNodeId("nodeid").setQuery("foo").setMethod(ChooseMethod.LESS_PLAYED_2).build(), respObs));
		o.verify(this.dbSearchParser).parseSearchForChoose("( foo ) AND f~^/foo/bar/bat", Set.of(), 0, ChooseMethod.LESS_PLAYED_2);
	}

	@Test
	public void itServesContent() throws Exception {
		final ReadMediaRequest req = ReadMediaRequest.newBuilder().setId("someid").build();
		final byte[] data = mockItemFileData("someid", "parentid", 1000 * 1024);

		final ServerCallStreamObserver<ReadMediaReply> respObs = mock(ServerCallStreamObserver.class);
		when(respObs.isReady()).thenReturn(true);
		this.ctxWithUser.run(() -> this.undertest.readMedia(req, respObs));

		verify(respObs, Mockito.never()).onError(any(Throwable.class));
		final List<ReadMediaReply> msgs = getRespMsgs(4, respObs);
		assertEquals(1000 * 1024, msgs.get(0).getTotalFileLength());
		assertEquals("image/jpeg", msgs.get(0).getMimeType());
		assertFalse(msgs.get(0).hasRangeIndex());
		assertArrayEquals(data, joinContent(msgs).toByteArray());

		this.metricAssert.assertCounter("rpc_chunks_sent", Labels.of(), 4);
	}

	@Test
	public void itHandlesSmallStartRangeRequest() throws Exception {
		testRangeRequest(0, 99, 1000, 1);
	}

	@Test
	public void itHandlesSmallMiddleRangeRequest() throws Exception {
		testRangeRequest(200, 499, 1000, 1);
	}

	@Test
	public void itHandlesSmallEndRangeRequest() throws Exception {
		testRangeRequest(500, 999, 1000, 1);
	}

	@Test
	public void itHandlesBigStartRangeRequest() throws Exception {
		testRangeRequest(0, (int) (2.5 * 256 * 1024), 1000 * 1024, 3);
	}

	@Test
	public void itHandlesBigMiddleRangeRequest() throws Exception {
		testRangeRequest((int) (0.3 * 256 * 1024), 3 * 256 * 1024, 1000 * 1024, 3);
	}

	@Test
	public void itHandlesBigEndRangeRequest() throws Exception {
		testRangeRequest((int) (1.5 * 256 * 1024), (1024 * 1024) - 1, 1024 * 1024, 3);
	}

	private void testRangeRequest(final int first, final int last, final int fileLength, final int expectedChunkCount) throws IOException {
		final ReadMediaRequest req = ReadMediaRequest.newBuilder()
				.setId("someid")
				.addRange(Range.newBuilder().setFirst(first).setLast(last).build())
				.build();
		final byte[] data = mockItemFileData("someid", "parentid", fileLength);

		final ServerCallStreamObserver<ReadMediaReply> respObs = mock(ServerCallStreamObserver.class);
		when(respObs.isReady()).thenReturn(true);
		this.ctxWithUser.run(() -> this.undertest.readMedia(req, respObs));

		verify(respObs, Mockito.never()).onError(any(Throwable.class));
		final byte[] expected = new byte[last - first + 1];
		System.arraycopy(data, first, expected, 0, expected.length);
		final List<ReadMediaReply> msgs = getRespMsgs(expectedChunkCount, respObs);
		assertEquals(fileLength, msgs.get(0).getTotalFileLength());
		assertEquals("image/jpeg", msgs.get(0).getMimeType());
		assertEquals(0, msgs.get(0).getRangeIndex());
		assertArrayEquals(expected, joinContent(msgs).toByteArray());
	}

	@Test
	public void itGetsItemWithTagAuth() throws Exception {
		final User authTagUser = FakeAuth.userWithAuthTags("authtag");
		final AuthList authList = FakeAuth.listOfUsers(authTagUser);
		final Context ctx = Context.current().withValue(JwtInterceptor.USER_CONTEXT_KEY, authTagUser);

		final MockContent mockContent = setupFakeContent();
		final MockMediaMetadataStore mockMediaMetadataStore = setupFakeDb();

		final String idNodeAuth = mockMediaMetadataStore.addFileWithTags();
		final ContentNode nodeDirectAuth = mockContent.addMockDir("node-direct-auth", authList);
		mockContent.addMockItem(idNodeAuth, nodeDirectAuth);
		verifyHasMedia(ctx, idNodeAuth, FileExistance.EXISTS);

		final String idTagAuth = mockMediaMetadataStore.addFileWithTags("authtag");
		final ContentNode nodeNoAuth = mockContent.addMockDir("node-no-auth", FakeAuth.listOfUsers(FakeAuth.user()));
		final ContentItem tagItem = mockContent.addMockItem(idTagAuth, nodeNoAuth);
		verifyHasMedia(ctx, idTagAuth, FileExistance.UNKNOWN);
		tagItem.setAuthTags(Set.of("authtag"));
		verifyHasMedia(ctx, idTagAuth, FileExistance.EXISTS);
	}

	private void verifyHasMedia(final Context ctx, final String itemId, final FileExistance existance) {
		final HasMediaRequest req = HasMediaRequest.newBuilder().setId(itemId).build();

		final StreamObserver<HasMediaReply> respObs = mock(ServerCallStreamObserver.class);
		ctx.run(() -> this.undertest.hasMedia(req, respObs));

		final ArgumentCaptor<HasMediaReply> cap = ArgumentCaptor.forClass(HasMediaReply.class);
		verify(respObs).onNext(cap.capture());
		verify(respObs).onCompleted();

		assertEquals(existance, cap.getValue().getExistence());
		if (existance == FileExistance.EXISTS) assertEquals(itemId, cap.getValue().getItem().getId());
	}

	@SuppressWarnings("resource")
	@Test
	public void itRecordsPlayback() throws Exception {
		final ContentNode node = mockNode("parent");
		mockItem("someid", node.getId());

		final long time = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(30);
		final RecordPlaybackRequest req = RecordPlaybackRequest.newBuilder()
				.setId("someid")
				.setStartTimeMillis(time)
				.setCompleted(true)
				.build();

		final StreamObserver<RecordPlaybackReply> respObs = mock(StreamObserver.class);
		this.ctxWithUser.run(() -> this.undertest.recordPlayback(req, respObs));

		final InOrder ord = inOrder(this.writableMediaDb);
		ord.verify(this.writableMediaDb).recordPlayback("someid", time, true);
		ord.verify(this.writableMediaDb).close();
		verify(respObs).onNext(RecordPlaybackReply.newBuilder().build());
		verify(respObs).onCompleted();

		this.undertest.recordPlayback(req, respObs);
		ord.verifyNoMoreInteractions();
	}

	@SuppressWarnings({ "resource", "unchecked" })
	@Test
	public void itChecksAuthWhenRecordingPlayback() throws Exception {
		final ContentNode node = mockNode("parent");
		mockItem("someid", node.getId());

		final long time = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(30);
		final RecordPlaybackRequest req = RecordPlaybackRequest.newBuilder()
				.setId("someid")
				.setStartTimeMillis(time)
				.setCompleted(true)
				.build();

		final StreamObserver<RecordPlaybackReply> respObs = mock(StreamObserver.class);

		when(node.isUserAuth(this.user)).thenReturn(false);
		this.undertest.recordPlayback(req, respObs);
		verifyErrorStatus(respObs, Code.NOT_FOUND);
		verifyNoInteractions(this.writableMediaDb);

		reset(respObs);
		this.ctxWithUser.run(() -> this.undertest.recordPlayback(req, respObs));
		verifyErrorStatus(respObs, Code.NOT_FOUND);
		verifyNoInteractions(this.writableMediaDb);

		when(node.isUserAuth(this.user)).thenReturn(true);
		this.ctxWithUser.run(() -> this.undertest.recordPlayback(req, respObs));
		verify(this.writableMediaDb).recordPlayback("someid", time, true);

		verify(respObs).onNext(RecordPlaybackReply.newBuilder().build());
		verify(respObs).onCompleted();
	}

	@Test
	public void itUpdatesTags() throws Exception {
		final MockContent mockContent = setupFakeContent();
		final MockMediaMetadataStore mockMediaMetadataStore = setupFakeDb();

		final User tagUser = new User("testuser@client", null, ImmutableSet.of(Permission.EDITTAGS), null);
		final Context ctx = Context.current().withValue(JwtInterceptor.USER_CONTEXT_KEY, tagUser);
		final AuthList authList = AuthList.ofNameAndPermission("testuser@client", Permission.EDITTAGS);
		final ContentNode node = mockContent.addMockDir("some-parent-node", authList);

		final String id = mockMediaMetadataStore.addFileWithNameAndSuffexAndTags("thing 0", ".mp3", "existing");
		mockContent.addMockItem(MediaFormat.MP3, id, node, null);

		final UpdateTagsRequest req = UpdateTagsRequest.newBuilder()
				.addChange(TagChange.newBuilder()
						.setId(id)
						.setAction(TagAction.ADD)
						.addTag(MediaTag.newBuilder().setTag("foo00").setCls("bar00").build())
						.build())
				.addChange(TagChange.newBuilder()
						.setId(id)
						.setAction(TagAction.REMOVE)
						.addTag(MediaTag.newBuilder().setTag("existing").setCls("").build())
						.build())
				.build();

		final StreamObserver<UpdateTagsReply> respObs = mock(StreamObserver.class);
		ctx.run(() -> this.undertest.updateTags(req, respObs));
		verify(respObs).onNext(UpdateTagsReply.newBuilder().build());
		verify(respObs).onCompleted();

		final Collection<Tag> actualAll = this.mediaDb.getTags(id, false, false);
		assertThat(actualAll, hasSize(1));
		final Tag actualTag = actualAll.iterator().next();
		assertEquals("foo00", actualTag.getTag());
		assertEquals("bar00", actualTag.getCls());

		verify(this.tagAutocompleter).changeTagCount("foo00", 1);
		verify(this.tagAutocompleter).changeTagCount("existing", -1);
	}

	@Test
	public void itUpdatesExcluded() throws Exception {
		final MockContent mockContent = setupFakeContent();
		final MockMediaMetadataStore mockMediaMetadataStore = setupFakeDb();

		final User tagUser = new User("testuser@client", null, ImmutableSet.of(Permission.EDITTAGS), null);
		final Context ctx = Context.current().withValue(JwtInterceptor.USER_CONTEXT_KEY, tagUser);
		final AuthList authList = AuthList.ofNameAndPermission("testuser@client", Permission.EDITTAGS);
		final ContentNode node = mockContent.addMockDir("some-parent-node", authList);

		final String id1 = mockMediaMetadataStore.addFileWithName("thing 1");
		final String id2 = mockMediaMetadataStore.addFileWithName("thing 2");
		mockContent.addMockItem(id1, node);
		mockContent.addMockItem(id2, node);

		try (final WritableMediaDb w = this.mediaDb.getWritable()) {
			w.setFileExcluded(id2, true, System.currentTimeMillis(), true);
			w.commit();
		}

		final UpdateExcludedRequest req = UpdateExcludedRequest.newBuilder()
				.addChange(ExcludedChange.newBuilder()
						.setId(id1)
						.setExcluded(true)
						.build())
				.addChange(ExcludedChange.newBuilder()
						.setId(id2)
						.setExcluded(false)
						.build())
				.build();

		final StreamObserver<UpdateExcludedReply> respObs = mock(StreamObserver.class);
		ctx.run(() -> this.undertest.updateExcluded(req, respObs));
		verify(respObs).onNext(UpdateExcludedReply.newBuilder().build());
		verify(respObs).onCompleted();

		assertEquals(true, this.mediaDb.getPlayback(id1).isExcluded());
		assertEquals(false, this.mediaDb.getPlayback(id2).isExcluded());
	}

	@Test
	public void itServesTopTags() throws Exception {
		final Set<BigInteger> authIds = this.contentTree.getAuthSet().authIdsForUser(this.user);

		when(this.mediaDb.readIdForCollection(null)).thenReturn(FileData.UNDEFINED_COLLECTION);
		when(this.dbCache.dirTopTags(eq(authIds), isNull(), eq(FileData.UNDEFINED_COLLECTION), anyLong()))
				.thenReturn(List.of(new TagFrequency("foo", 123)));

		final ContentNode node = mockNode("bar");
		when(node.getFile()).thenReturn(new File("/bar"));
		when(this.dbCache.dirTopTags(eq(authIds), eq("/bar"), eq(FileData.UNDEFINED_COLLECTION), anyLong()))
				.thenReturn(List.of(new TagFrequency("bar", 456)));

		when(this.mediaDb.readIdForCollection("The Collection")).thenReturn(864);
		when(this.dbCache.dirTopTags(eq(authIds), isNull(), eq(864), anyLong()))
				.thenReturn(List.of(new TagFrequency("bat", 789)));

		final Map<TopTagsRequest, TopTagsReply> params = Map.of(
				TopTagsRequest.newBuilder().build(),
				TopTagsReply.newBuilder()
						.addTag(TagAndCount.newBuilder()
								.setTag(MediaTag.newBuilder().setTag("foo").build())
								.setCount(123)
								.build())
						.build(),
				TopTagsRequest.newBuilder().setNodeId("bar").build(),
				TopTagsReply.newBuilder()
						.addTag(TagAndCount.newBuilder()
								.setTag(MediaTag.newBuilder().setTag("bar").build())
								.setCount(456)
								.build())
						.build(),
				TopTagsRequest.newBuilder().setCollectionName("The Collection").build(),
				TopTagsReply.newBuilder()
						.addTag(TagAndCount.newBuilder()
								.setTag(MediaTag.newBuilder().setTag("bat").build())
								.setCount(789)
								.build())
						.build());

		for (final Entry<TopTagsRequest, TopTagsReply> p : params.entrySet()) {
			final StreamObserver<TopTagsReply> respObs = mock(StreamObserver.class);
			try (final CancellableContext ctx = this.ctxWithUser.withDeadlineAfter(10, TimeUnit.SECONDS, this.schEx)) {
				ctx.run(() -> this.undertest.topTags(p.getKey(), respObs));
			}
			verify(respObs).onNext(p.getValue());
			verify(respObs).onCompleted();
		}
	}

	@Test
	public void itSearchesTags() throws Exception {
		when(this.tagAutocompleter.suggestTags("fo")).thenReturn(List.of(new TagFrequency("foobar", 123)));
		when(this.tagAutocompleter.suggestFragments("ob")).thenReturn(List.of(new TagFrequency("foobar", 456)));

		final Map<SearchTagsRequest, SearchTagsReply> params = Map.of(
				SearchTagsRequest.newBuilder()
						.setMode(TagSearchMode.TAG_STARTS_WITH)
						.setQuery("fo")
						.build(),
				SearchTagsReply.newBuilder()
						.addTag(TagAndCount.newBuilder()
								.setTag(MediaTag.newBuilder().setTag("foobar").build())
								.setCount(123)
								.build())
						.build(),
				SearchTagsRequest.newBuilder()
						.setMode(TagSearchMode.TAG_CONTAINS)
						.setQuery("ob")
						.build(),
				SearchTagsReply.newBuilder()
						.addTag(TagAndCount.newBuilder()
								.setTag(MediaTag.newBuilder().setTag("foobar").build())
								.setCount(456)
								.build())
						.build());

		for (final Entry<SearchTagsRequest, SearchTagsReply> p : params.entrySet()) {
			final StreamObserver<SearchTagsReply> respObs = mock(StreamObserver.class);
			this.ctxWithUser.run(() -> this.undertest.searchTags(p.getKey(), respObs));
			verify(respObs).onNext(p.getValue());
			verify(respObs).onCompleted();
		}
	}

	private static void verifyErrorStatus(final StreamObserver<?> observer, final Code code) {
		final ArgumentCaptor<StatusRuntimeException> cap = ArgumentCaptor.forClass(StatusRuntimeException.class);
		final InOrder ord = inOrder(observer);
		ord.verify(observer).onError(cap.capture());
		assertEquals(code, cap.getValue().getStatus().getCode());
		ord.verifyNoMoreInteractions();
	}

	private byte[] mockItemFileData(final String id, final String parentId, final int length) throws IOException {
		final ContentItem item = mockItem(id, parentId);
		mockNode(parentId);
		return makeFile(item, length);
	}

	private ContentNode mockNode(final String id) {
		final ContentNode node = mockNode(id, "0");
		this.contentTree.getRootNode().addNodeIfAbsent(node);
		return node;
	}

	private ContentNode mockNode(final String id, final String parentId) {
		return mockNode(id, parentId, null);
	}

	private ContentNode mockNode(final String id, final String parentId, final String collection) {
		return mockNode(id, parentId, collection, false);
	}

	private ContentNode mockNode(final String id, final String parentId, final boolean isAlbum) {
		return mockNode(id, parentId, null, isAlbum);
	}

	private ContentNode mockNode(final String id, final String parentId, final String collection, final boolean isAlbum) {
		final ContentNode node = mock(ContentNode.class);
		when(node.getId()).thenReturn(id);
		when(node.getTitle()).thenReturn("title for " + id);
		when(node.getParentId()).thenReturn(parentId);
		when(node.isUserAuth(this.user)).thenReturn(true);
		when(node.getCollection()).thenReturn(collection);
		when(node.isAlbum()).thenReturn(isAlbum);
		this.contentTree.addNode(node);
		return node;
	}

	private ContentItem mockItem(final String id, final String parentId) {
		final ContentItem item = mock(ContentItem.class);
		when(item.getId()).thenReturn(id);
		when(item.getParentId()).thenReturn(parentId);
		when(item.getTitle()).thenReturn("title for " + id);
		when(item.getFormat()).thenReturn(MediaFormat.JPEG);
		when(item.getFileLength()).thenReturn(13L);
		this.contentTree.addItem(item);
		return item;
	}

	private byte[] makeFile(final ContentItem item, final int length) throws IOException {
		final File file = this.tmp.newFile();
		final byte[] data = new byte[length];
		fillArray(data);
		FileUtils.writeByteArrayToFile(file, data);
		when(item.getFile()).thenReturn(file);
		return data;
	}

	private static void fillArray(final byte[] arr) {
		final Random rnd = new Random();
		for (int i = 0; i < arr.length; i++) {
			arr[i] = (byte) rnd.nextInt();
		}
	}

	private static List<ReadMediaReply> getRespMsgs(final int expectedChunks, final StreamObserver<ReadMediaReply> respObs) {
		final ArgumentCaptor<ReadMediaReply> cap = ArgumentCaptor.forClass(ReadMediaReply.class);
		verify(respObs, times(expectedChunks)).onNext(cap.capture());
		return cap.getAllValues();
	}

	private static ByteArrayOutputStream joinContent(final List<ReadMediaReply> msgs) throws IOException {
		final ByteArrayOutputStream actual = new ByteArrayOutputStream();
		for (final ReadMediaReply r : msgs) {
			r.getContent().writeTo(actual);
		}
		return actual;
	}

}
