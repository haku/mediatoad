package mediatoad.ui;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.io.IOException;
import java.util.List;
import java.util.Set;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import faecommon.servlet.MockHttpServletRequest;
import faecommon.servlet.MockHttpServletResponse;
import mediatoad.FakeServletCommon;
import mediatoad.auth.AuthList;
import mediatoad.auth.FakeAuth;
import mediatoad.auth.Permission;
import mediatoad.auth.ReqAttr;
import mediatoad.auth.Users.User;
import mediatoad.db.InMemoryMediaDb;
import mediatoad.db.MediaDb;
import mediatoad.db.TagAutocompleter;
import mediatoad.db.WritableMediaDb;
import mediatoad.media.ContentItem;
import mediatoad.media.ContentNode;
import mediatoad.media.ContentTree;
import mediatoad.media.MediaFormat;
import mediatoad.media.MockContent;

public class ItemServletTest {

	@Rule public TemporaryFolder tmp = new TemporaryFolder();

	private ContentTree contentTree;
	private MockContent mockContent;
	private ItemServlet undertest;
	private MediaDb mediaDb;
	private TagAutocompleter tagAutocompleter;

	private MockHttpServletRequest req;
	private MockHttpServletResponse resp;
	private User user;

	@Before
	public void before() throws Exception {
		this.contentTree = new ContentTree();
		this.mockContent = new MockContent(this.contentTree, this.tmp);
		this.mediaDb = spy(new InMemoryMediaDb());
		this.tagAutocompleter = mock(TagAutocompleter.class);
		this.undertest = new ItemServlet(FakeServletCommon.makeWithDbEnabled(this.contentTree), this.contentTree, this.mediaDb, this.tagAutocompleter);

		this.req = new MockHttpServletRequest();
		this.resp = new MockHttpServletResponse();
		this.user = FakeAuth.user();
	}

	@Test
	public void itRendersImage() throws Exception {
		givenReqForUnprotectedItem(MediaFormat.JPEG);

		this.undertest.doGet(this.req, this.resp);

		assertEquals(200, this.resp.getStatus());
		assertThat(this.resp.getOutputAsString(), containsString("<img src=\"../c/id00.jpeg\">"));
	}

	@Test
	public void itRendersVideo() throws Exception {
		final ContentItem vid = givenReqForUnprotectedItem(MediaFormat.MP4);
		final ContentItem subs = this.mockContent.givenMockItems(MediaFormat.VTT, 1, this.contentTree.getNode(vid.getParentId())).get(0);
		vid.addAttachmentIfNotPresent(subs);

		this.undertest.doGet(this.req, this.resp);

		assertEquals(200, this.resp.getStatus());
		assertThat(this.resp.getOutputAsString(),  containsString("<video controls>"));
		assertThat(this.resp.getOutputAsString(),  containsString("<source src=\"../c/id00.mp4\" type=\"video/mp4\" />"));
		assertThat(this.resp.getOutputAsString(),
				containsString("<track label=\"" + subs.getTitle() + "\" kind=\"subtitles\" src=\"../c/" + subs.getId() + ".vtt\" />"));
		assertThat(this.resp.getOutputAsString(),  containsString("attachment: " + subs.getFile().getAbsolutePath() + " (text/vtt)"));
	}

	// TODO update this once there is proper viewer support.
	@Test
	public void itRendersAudio() throws Exception {
		givenReqForUnprotectedItem(MediaFormat.OGG);

		this.undertest.doGet(this.req, this.resp);

		assertEquals(200, this.resp.getStatus());
		assertThat(this.resp.getOutputAsString(),  containsString("<p>[ Browser does not suport playing this file ]</p>"));
	}

	@Test
	public void itDoesNotShowTagAddWhenNotLoggedIn() throws Exception {
		givenReqForUnprotectedItem();

		this.undertest.doGet(this.req, this.resp);

		assertEquals(200, this.resp.getStatus());
		assertThat(this.resp.getOutputAsString(), not(containsString("Add")));  // TODO make better along with following test.
	}

	@Test
	public void itRendersItemWithAddTagBox() throws Exception {
		givenReqForUnprotectedItem();
		givenUserWithEditTagsPermission();

		this.undertest.doGet(this.req, this.resp);

		assertEquals(200, this.resp.getStatus());
		// TODO this assert could be much better.
		assertThat(this.resp.getOutputAsString(), containsString("<input type=\"submit\" value=\"Add\">"));
	}

	@Test
	public void itRendersProtectedItemWithAddTagBox() throws Exception {
		final AuthList authlist = makeAuthListWithEdittags();
		givenReqForItem(authlist);
		givenUserWithEditTagsPermission();

		this.undertest.doGet(this.req, this.resp);

		assertEquals(200, this.resp.getStatus());
		// TODO this assert could be much better.
		assertThat(this.resp.getOutputAsString(), containsString("<input type=\"submit\" value=\"Add\">"));
	}

	@Test
	public void itDoesNotRenderProtectedItemWhenNoAuth() throws Exception {
		final AuthList authlist = mock(AuthList.class);
		final ContentItem item = givenReqForItem(authlist);

		this.req.setPathInfo("/" + item.getId());
		this.undertest.doGet(this.req, this.resp);
		assertEquals(401, this.resp.getStatus());

		this.resp = new MockHttpServletResponse();
		ReqAttr.ALLOW_EDIT_TAGS.set(this.req, Boolean.TRUE);
		this.undertest.doPost(this.req, this.resp);
		assertEquals(401, this.resp.getStatus());
	}

	@Test
	public void itRendersProtectedItemWithTagAuth() throws Exception {
		final ContentItem item = givenReqForItem(FakeAuth.listOfUsers(FakeAuth.user()));
		item.setAuthTags(Set.of("authtag"));

		this.req.setPathInfo("/" + item.getId());
		this.undertest.doGet(this.req, this.resp);
		assertEquals(401, this.resp.getStatus());

		this.resp = new MockHttpServletResponse();
		ReqAttr.USER.set(this.req, FakeAuth.userWithAuthTags("authtag"));

		this.undertest.doGet(this.req, this.resp);
		assertEquals(200, this.resp.getStatus());
		assertThat(this.resp.getOutputAsString(), containsString("<img src=\"../c/id00.jpeg\">"));
	}

	@Test
	public void itBlocksAddingTagsIfNotPermitted() throws Exception {
		givenReqForUnprotectedItem();
		givenAddTagParams();

		this.undertest.doPost(this.req, this.resp);

		assertEquals("Forbidden\n", this.resp.getOutputAsString());
		assertEquals(403, this.resp.getStatus());
		verifyNoInteractions(this.mediaDb);
		verifyNoInteractions(this.tagAutocompleter);
	}

	@Test
	public void itBlocksRemovingTagsIfNotPermitted() throws Exception {
		givenReqForUnprotectedItem();
		givenRmTagParams();

		this.undertest.doPost(this.req, this.resp);

		assertEquals("Forbidden\n", this.resp.getOutputAsString());
		assertEquals(403, this.resp.getStatus());
		verifyNoInteractions(this.mediaDb);
	}

	@Test
	public void itBlocksAddingTagsToProtectedItemIfNotPermitted() throws Exception {
		final AuthList authlist = makeAuthList();
		givenReqForItem(authlist);
		givenAddTagParams();
		givenUserWithEditTagsPermission();

		this.undertest.doPost(this.req, this.resp);

		assertEquals("Forbidden\n", this.resp.getOutputAsString());
		assertEquals(403, this.resp.getStatus());
		verifyNoInteractions(this.mediaDb);
		verifyNoInteractions(this.tagAutocompleter);
	}

	@Test
	public void itAddsTagToUnprotectedItem() throws Exception {
		final ContentItem item = givenReqForUnprotectedItem();
		final String tagToAdded = givenAddTagParams();
		givenUserWithEditTagsPermission();

		this.undertest.doPost(this.req, this.resp);

		assertEquals("Tag added.\n", this.resp.getOutputAsString());
		assertEquals(303, this.resp.getStatus());
		assertEquals(item.getId() + "?autofocus=addtag", this.resp.getHeader("Location"));
		assertEquals(tagToAdded, this.mediaDb.getTags(item.getId(), true, false).iterator().next().getTag());

		verify(this.tagAutocompleter).addOrIncrementTag(tagToAdded);
	}

	@Test
	public void itAddsTagToUnprotectedItemWhenNotDefaultHttpOpen() throws Exception {
		givenReqForItem(FakeAuth.defaultAllUsers(this.user));
		givenAddTagParams();
		givenUserWithEditTagsPermission();

		this.undertest.doPost(this.req, this.resp);

		assertEquals("Tag added.\n", this.resp.getOutputAsString());
	}

	@Test
	public void itAddsTagToProtectedItemIfPermitted() throws Exception {
		final AuthList authlist = makeAuthListWithEdittags();
		final ContentItem item = givenReqForItem(authlist);
		final String tagToAdded = givenAddTagParams();
		givenUserWithEditTagsPermission();

		this.undertest.doPost(this.req, this.resp);

		assertEquals("Tag added.\n", this.resp.getOutputAsString());
		assertEquals(303, this.resp.getStatus());
		assertEquals(tagToAdded, this.mediaDb.getTags(item.getId(), true, false).iterator().next().getTag());

		verify(this.tagAutocompleter).addOrIncrementTag(tagToAdded);
	}

	@Test
	public void itRemovesTagFromUnprotectedItem() throws Exception {
		final ContentItem item = givenReqForUnprotectedItem();
		final String tagToRm = givenRmTagParams();

		try (final WritableMediaDb w = this.mediaDb.getWritable()) {
			w.addTag(item.getId(), tagToRm, 1);
			w.commit();
		}
		givenUserWithEditTagsPermission();

		this.undertest.doPost(this.req, this.resp);

		assertEquals("Tags removed.\n", this.resp.getOutputAsString());
		assertEquals(303, this.resp.getStatus());
		assertEquals(item.getId(), this.resp.getHeader("Location"));
		assertFalse(this.mediaDb.getTags(item.getId(), true, false).iterator().hasNext());

		verify(this.tagAutocompleter).decrementTag(tagToRm);
	}

	private AuthList makeAuthList() {
		return FakeAuth.listOfUsers(this.user);
	}

	private AuthList makeAuthListWithEdittags() {
		return FakeAuth.listOfUserWithPermission(this.user, Permission.EDITTAGS);
	}

	private ContentItem givenReqForUnprotectedItem() throws IOException {
		return givenReqForItem(null);
	}

	private ContentItem givenReqForUnprotectedItem(final MediaFormat format) throws IOException {
		return givenReqForItem(null, format);
	}

	private ContentItem givenReqForItem(final AuthList authlist) throws IOException {
		return givenReqForItem(authlist, MediaFormat.JPEG);
	}

	private ContentItem givenReqForItem(final AuthList authlist, final MediaFormat format) throws IOException {
		final ContentNode dir = this.mockContent.addMockDir("dir", this.contentTree.getRootNode(), authlist);
		final List<ContentItem> items = this.mockContent.givenMockItems(format, 10, dir);

		final ContentItem item = items.get(0);
		this.req.setPathInfo("/" + item.getId());
		return item;
	}

	private void givenUserWithEditTagsPermission() {
		ReqAttr.USER.set(this.req, this.user);
		ReqAttr.ALLOW_EDIT_TAGS.set(this.req, Boolean.TRUE);
	}

	private String givenAddTagParams() {
		final String tag = "mytag";
		this.req.setParameter("action", "addtag");
		this.req.setParameter("addTag", tag + " ");
		return tag;
	}

	private String givenRmTagParams() {
		this.req.setParameter("action", "rmtags");
		this.req.setParameter("b64tag", "bXl0YWc=:");
		return "mytag";
	}

}
