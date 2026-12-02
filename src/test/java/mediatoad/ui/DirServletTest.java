package mediatoad.ui;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.CharArrayWriter;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.junit.Before;
import org.junit.Ignore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.github.mustachejava.DefaultMustacheFactory;
import com.github.mustachejava.Mustache;
import com.github.mustachejava.reflect.ReflectionObjectHandler;
import com.google.common.collect.ImmutableMap;

import faecommon.servlet.MockHttpServletRequest;
import faecommon.servlet.MockHttpServletResponse;
import mediatoad.FakeServletCommon;
import mediatoad.auth.AuthList;
import mediatoad.auth.FakeAuth;
import mediatoad.auth.ReqAttr;
import mediatoad.auth.Users.User;
import mediatoad.db.DbCache;
import mediatoad.db.DirPrefs;
import mediatoad.db.FileData;
import mediatoad.db.InMemoryMediaDb;
import mediatoad.db.MediaDb;
import mediatoad.db.TagFrequency;
import mediatoad.db.WritableMediaDb;
import mediatoad.media.ContentGroup;
import mediatoad.media.ContentItem;
import mediatoad.media.ContentNode;
import mediatoad.media.ContentServingHistory;
import mediatoad.media.ContentTree;
import mediatoad.media.MediaFormat;
import mediatoad.media.MockContent;
import mediatoad.media.ThumbnailGenerator;

public class DirServletTest {

	@Rule public TemporaryFolder tmp = new TemporaryFolder();

	private ServletCommon servletCommon;
	private ContentTree contentTree;
	private MockContent mockContent;
	private ThumbnailGenerator thumbnailGenerator;
	private DirServlet undertest;

	private MockHttpServletRequest req;
	private MockHttpServletResponse resp;

	@Before
	public void before() throws Exception {
		this.contentTree = new ContentTree();
		this.mockContent = new MockContent(this.contentTree, this.tmp);

		this.thumbnailGenerator = new ThumbnailGenerator(this.tmp.getRoot());
		final ContentServingHistory contentServingHistory = new ContentServingHistory();
		this.servletCommon = FakeServletCommon.make(this.contentTree, "hostName", contentServingHistory);
		this.undertest = new DirServlet(this.servletCommon, this.contentTree, this.thumbnailGenerator, null, null);

		resetRequest();
	}

	private void resetRequest() {
		this.req = new MockHttpServletRequest();
		this.resp = new MockHttpServletResponse();
	}

	@Test
	public void itReturnsNodeAsHtmlPage() throws Exception {
		final List<ContentNode> mockDirs = this.mockContent.givenMockDirs(1);
		final ContentNode mockDir = mockDirs.get(0);
		final ContentNode subDir = this.mockContent.addMockDir("subdir", mockDir);
		final List<ContentItem> items = this.mockContent.givenMockItems(MediaFormat.MP3, 5, mockDir);
		final List<ContentItem> thumbItems = this.mockContent.givenMockItems(MediaFormat.JPEG, 3, mockDir);

		for (final ContentItem i : items) {
			i.reload();
			i.setFileLength(10000L);
			i.setDurationMillis(123456);
		}

		this.req.setPathInfo("/" + mockDir.getId());
		this.undertest.doGet(this.req, this.resp);
		assertEquals(200, this.resp.getStatus());

		final String page = this.resp.getOutputAsString();
		assertThat(page, containsString("<title>dir 0 - MediaToad (hostName)</title>"));

		assertThat(page, containsString(
				"<li><a href=\"../d/" + subDir.getId() + "\" autofocus>"
						+ subDir.getTitle() + "</a></li>"));

		for (final ContentItem i : items) {
			assertThat(page, containsString(
					"<li><a href=\"../i/" + i.getId() + "?node&#61;" + mockDir.getId() + "\">"
							+ i.getFile().getName() + "</a>"
							+ " [<a href=\"../c/" + i.getId() + "." + i.getFormat().getExt()
							+ "\" download=\"" + i.getId() + "." + i.getFormat().getExt() + "\">9.8 KiB</a>]"
							+ " (00:02:03)</li>"));
		}

		for (final ContentItem thumb : thumbItems) {
			assertThat(page, containsString(
					"<span class=\"thumbnail \" item_id=\"" + thumb.getId() + "\">"
							+ "<a href=\"../i/" + thumb.getId() + "?node=" + mockDir.getId() + "\">"
							+ "<img src=\"../t/" + thumb.getId() + "\" title=\"" + thumb.getTitle() + "\">"
							+ "</a></span>"));
		}
	}

	@Test
	public void itSortsItems() throws Exception {
		final List<ContentNode> mockDirs = this.mockContent.givenMockDirs(1);
		final ContentNode mockDir = mockDirs.get(0);
		final List<ContentItem> items = this.mockContent.givenMockItems(MediaFormat.JPEG, 5, mockDir);

		items.get(3).setModifiedMillis(1234567004L);
		items.get(0).setModifiedMillis(1234567003L);
		items.get(4).setModifiedMillis(1234567002L);
		items.get(1).setModifiedMillis(1234567001L);
		items.get(2).setModifiedMillis(1234567000L);

		this.req.setPathInfo("/" + mockDir.getId());
		this.req.setParameter("sort", "modified");
		this.undertest.doGet(this.req, this.resp);

		final String page = this.resp.getOutputAsString();
		assertEquals(200, this.resp.getStatus());

		final Matcher m = Pattern.compile("i/[^?]+").matcher(page);
		final List<String> actualIds = m.results().map(a -> a.group()).collect(Collectors.toList());
		assertEquals(Arrays.asList("i/id4", "i/id1", "i/id5", "i/id2", "i/id3"), actualIds);

		assertThat(page, containsString("<a href=\"../i/id1?node=dir0&sort=modified\">"));
	}

	@Test
	public void itShowsFavourites() throws Exception {
		final MediaDb db = new InMemoryMediaDb();
		this.undertest = new DirServlet(this.servletCommon, this.contentTree, this.thumbnailGenerator, db, null);

		final List<ContentNode> mockDirs = this.mockContent.givenMockDirs(1);
		final ContentNode mockDir = mockDirs.get(0);
		final ContentNode subDir = this.mockContent.addMockDir("subdir", mockDir);

		try (final WritableMediaDb w = db.getWritable()) {
			w.setNodePref(subDir.getId(), DirPrefs.PREF_KEY_FAVOURITE, Boolean.TRUE.toString());
			w.commit();
		}

		this.req.setPathInfo("/" + ContentGroup.ROOT.getId());
		this.undertest.doGet(this.req, this.resp);
		assertEquals(200, this.resp.getStatus());

		final String page = this.resp.getOutputAsString();

		assertThat(page, containsString(
				"<li><a href=\"../d/" + subDir.getId() + "\" autofocus>"
						+ subDir.getTitle() + "</a></li>"));
	}

	@Test
	public void itShowsCollections() throws Exception {
		this.mockContent.addMockDir("idB0", "BBBB");
		this.mockContent.addMockDir("idA0", "AAAAAA");
		this.mockContent.addMockDir("idnocol");

		this.req.setPathInfo("/" + ContentGroup.ROOT.getId());
		this.undertest.doGet(this.req, this.resp);
		assertEquals(200, this.resp.getStatus());

		final String page = this.resp.getOutputAsString();
		assertThat(page, containsString(
				"<div class=\"group\">\n"
				+ "		<h4>AAAAAA</h4>\n"
				+ "		<ul class=\"items\">\n"
				+ "			<li><a href=\"../d/idA0\" autofocus>idA0</a></li>\n"
				+ "		</ul>\n"
				+ "	</div>\n"
				+ "	<div class=\"group\">\n"
				+ "		<h4>BBBB</h4>\n"
				+ "		<ul class=\"items\">\n"
				+ "			<li><a href=\"../d/idB0\" autofocus>idB0</a></li>\n"
				+ "		</ul>\n"
				+ "	</div>"));
		assertThat(page, containsString("<li><a href=\"../d/idnocol\">idnocol</a></li>"));
	}

	@Test
	public void itPaginates() throws Exception {
		final List<ContentNode> mockDirs = this.mockContent.givenMockDirs(1);
		final ContentNode mockDir = mockDirs.get(0);
		this.mockContent.givenMockItems(MediaFormat.JPEG, 15, mockDir);

		this.req.setPathInfo("/" + mockDir.getId());
		this.req.setParameter("offset", "3");
		this.req.setParameter("limit", "5");
		this.undertest.doGet(this.req, this.resp);

		final String page = this.resp.getOutputAsString();
		assertEquals(200, this.resp.getStatus());

		final Matcher m = Pattern.compile("i/[^?]+").matcher(page);
		final List<String> actualIds = m.results().map(a -> a.group()).collect(Collectors.toList());
		assertEquals(Arrays.asList("i/id04", "i/id05", "i/id06", "i/id07", "i/id08"), actualIds);

		assertThat(page, containsString("<a class=\"nextpage\" href=\"?limit=5&offset=8\">Next Page</a>"));
	}

	@Test
	public void itFiltersOutProtectedNodes() throws Exception {
		final User user = FakeAuth.user();
		final AuthList authlist = FakeAuth.listOfUsers(user);

		final ContentNode openDir = this.mockContent.addMockDir("dir-open", this.contentTree.getRootNode());
		this.mockContent.givenMockItems(10, openDir);

		final ContentNode protecDir = this.mockContent.addMockDir("dir-protec", this.contentTree.getRootNode(), authlist);
		final List<ContentItem> protecItems = this.mockContent.givenMockItems(MediaFormat.MP3, 10, protecDir);

		this.req.setPathInfo("/" + ContentGroup.ROOT.getId());
		this.undertest.doGet(this.req, this.resp);

		assertThat(this.resp.getOutputAsString(), containsString("\"../d/dir-open\""));
		assertThat(this.resp.getOutputAsString(), not(containsString("dir-protec")));

		this.req.setPathInfo("/" + protecDir.getId());
		this.resp = new MockHttpServletResponse();
		this.undertest.doGet(this.req, this.resp);

		assertEquals(401, this.resp.getStatus());

		this.req.setPathInfo("/" + ContentGroup.ROOT.getId());
		ReqAttr.USER.set(this.req, user);
		this.resp = new MockHttpServletResponse();
		this.undertest.doGet(this.req, this.resp);

		assertThat(this.resp.getOutputAsString(), containsString("\"../d/dir-open\""));
		assertThat(this.resp.getOutputAsString(), containsString("\"../d/dir-protec\""));

		this.req.setPathInfo("/" + protecDir.getId());
		this.resp = new MockHttpServletResponse();
		this.undertest.doGet(this.req, this.resp);

		assertEquals(200, this.resp.getStatus());
		assertThat(this.resp.getOutputAsString(), containsString("i/" + protecItems.get(0).getId() + "?"));
	}

	@Test
	public void itServesRecent() throws Exception {
		this.mockContent.givenMockItems(1);
		this.req.setPathInfo("/" + ContentGroup.RECENT.getId());
		this.undertest.doGet(this.req, this.resp);

		assertEquals(200, this.resp.getStatus());
		assertThat(this.resp.getOutputAsString(), containsString("<h3>Recent"));
	}

	@Test
	public void itShowsTopTags() throws Exception {
		final DbCache dbCache = mock(DbCache.class);
		when(dbCache.nodePrefs(anyString())).thenReturn(DirPrefs.DEFAULT);

		this.undertest = new DirServlet(this.servletCommon, this.contentTree, this.thumbnailGenerator, null, dbCache);

		final List<ContentNode> mockDirs = this.mockContent.givenMockDirs(1);
		final ContentNode mockDir = mockDirs.get(0);

		when(dbCache.dirTopTags(any(), any(String.class), eq(FileData.UNDEFINED_COLLECTION))).thenReturn(Arrays.asList(new TagFrequency("foo", 2)));

		this.req.setPathInfo("/" + mockDir.getId());
		this.undertest.doGet(this.req, this.resp);
		final String page = this.resp.getOutputAsString();

		final String expectedPath = mockDir.getFile().getAbsolutePath()
				.replace(" ", "+")
				.replace("/", "%2F");
		assertThat(page, containsString("<a class=\"item\" href=\"../search?query=t%3Dfoo+f%7E%5E%22" + expectedPath + "%22\">foo (2)</a>"));
	}

	@Test
	public void itScopesSearchesToCurrentDir() throws Exception {
		final DbCache dbCache = mock(DbCache.class);
		when(dbCache.nodePrefs(anyString())).thenReturn(DirPrefs.DEFAULT);

		final MediaDb db = new InMemoryMediaDb();
		this.undertest = new DirServlet(this.servletCommon, this.contentTree, this.thumbnailGenerator, db, dbCache);

		final List<ContentNode> mockDirs = this.mockContent.givenMockDirs(1);
		final ContentNode mockDir = mockDirs.get(0);

		this.req.setPathInfo("/" + mockDir.getId());
		this.undertest.doGet(this.req, this.resp);
		final String page = this.resp.getOutputAsString();

		assertThat(page, containsString("<input type=\"hidden\" name=\"extra_query\" value=\"f~^&quot;" + mockDir.getFile().getAbsolutePath() + "&quot;\">"));
		assertThat(page, containsString("search here"));
	}

	@Test
	public void itReturnsNodeAsAZipFile() throws Exception {
		final List<ContentNode> mockDirs = this.mockContent.givenMockDirs(1);
		final ContentNode mockDir = mockDirs.get(0);
		final List<ContentItem> items = this.mockContent.givenMockItems(5, mockDir);
		final List<String> expectedNames = items.stream().map((i) -> i.getFile().getName()).collect(Collectors.toList());

		this.req.setPathInfo("/" + mockDir.getId() + ".zip");
		this.undertest.doGet(this.req, this.resp);

		assertEquals(200, this.resp.getStatus());

		final List<String> actualNames = new ArrayList<>();
		try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(this.resp.getOutputAsByteArray()))) {
			ZipEntry e;
			while ((e = zis.getNextEntry()) != null) {
				actualNames.add(e.getName());
			}
		}

		assertEquals(expectedNames, actualNames);
	}

	@Test
	public void itSetsPrefs() throws Exception {
		final MediaDb db = new InMemoryMediaDb();
		final DbCache dbCache = mock(DbCache.class);
		this.undertest = new DirServlet(this.servletCommon, this.contentTree, this.thumbnailGenerator, db, dbCache);

		final List<ContentNode> mockDirs = this.mockContent.givenMockDirs(1);
		final ContentNode mockDir = mockDirs.get(0);

		final List<String> prefs = List.of("favourite", "sort_by_modified", "video_thumbs");
		for (final String pref : prefs) {
			resetRequest();
			this.req.setPathInfo("/" + mockDir.getId());
			this.req.setParameter("action", "setprefs");
			this.req.setParameter(pref, "true");

			this.undertest.doPost(this.req, this.resp);
			assertEquals(403, this.resp.getStatus());

			// reuse req to ensure only difference is auth.
			this.resp = new MockHttpServletResponse();
			ReqAttr.ALLOW_EDIT_DIR_PREFS.set(this.req, Boolean.TRUE);
			this.undertest.doPost(this.req, this.resp);

			assertEquals("Prefs saved.\n", this.resp.getOutputAsString());
			assertEquals(303, this.resp.getStatus());
			assertEquals(mockDir.getId(), this.resp.getHeader("Location"));

			assertEquals(Map.of(pref, "true"), db.getNodePrefs(mockDir.getId()));
		}

	}

	/**
	 * mapScope:
	 * ReflectionObjectHandler: 10000 in 1800ms = 0.18ms per template
	 * SimpleObjectHandler:     10000 in 1400ms = 0.14ms per template
	 *
	 * classScope:
	 * ReflectionObjectHandler: 10000 in 1250ms = 0.13ms per template
	 * SimpleObjectHandler:     10000 in 1900ms = 0.19ms per template
	 *
	 * also classScope is 10x faster to build than mapScope.
	 */
	@Ignore("benchmark")
	@SuppressWarnings("resource")
	@Test
	public void itDoesAMicroBenckmark() throws Exception {
		final String template = "<ul>{{#list_items}}\n"
				+ "<li><a href=\"{{path_prefix}}{{path}}\">{{title}}</a></li>\n"
				+ "{{/list_items}}</ul>\n";

		final DefaultMustacheFactory mf = new DefaultMustacheFactory();

		// Choose 1 of these:
		mf.setObjectHandler(new ReflectionObjectHandler());
//		mf.setObjectHandler(new SimpleObjectHandler());

		final long start1 = System.nanoTime();
		final Map<String, Object> mapScope = new HashMap<>();
		final List<Map<String, String>> listItems = new ArrayList<>();
		mapScope.put("list_items", listItems);
		for (int i = 0; i < 500; i++) {
			listItems.add(ImmutableMap.of("path", "id" + i, "title", "title" + i));
		}
		final long duration1 = System.nanoTime() - start1;
		System.out.println("duration1: " + TimeUnit.NANOSECONDS.toNanos(duration1));

		final long start2 = System.nanoTime();
		final ViewClass classScope = new ViewClass();
		for (int i = 0; i < 500; i++) {
			final RowClass row = new RowClass("id" + i, "title" + i);
			classScope.list_items.add(row);
		}
		final long duration2 = System.nanoTime() - start2;
		System.out.println("duration2: " + TimeUnit.NANOSECONDS.toNanos(duration2));

		// Chose 1 of these:
//		final Object scope = mapScope;
		final Object scope = classScope;

		final Mustache mTemplate = mf.compile(new StringReader(template), "template");
		final CharArrayWriter output = new CharArrayWriter();
		mTemplate.execute(output, scope).flush();

		final long start3 = System.nanoTime();
		for (int i = 0; i < 10000; i++) {
			output.reset();
			mTemplate.execute(output, scope).flush();
		}
		final long duration3 = System.nanoTime() - start3;
		System.out.println("duration3: " + TimeUnit.NANOSECONDS.toMillis(duration3));
	}

	public static class ViewClass {
		public final List<RowClass> list_items = new ArrayList<>();
	}

	public static class RowClass {
		public final String path;
		public final String title;
		public RowClass(final String path, final String title) {
			this.path = path;
			this.title = title;
		}

	}

}
