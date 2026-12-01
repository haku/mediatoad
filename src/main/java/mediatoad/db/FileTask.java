package mediatoad.db;

import java.io.File;
import java.math.BigInteger;

import mediatoad.media.MediaIdCallback;

class FileTask {

	public enum Action {
		ID,
		GONE
	}

	private final Action action;
	private final File file;
	private final BigInteger auth;
	private final String collection;
	private final MediaIdCallback callback;
	private final FileData newFileData;
	private final Runnable genericCallback;

	public FileTask(final File file, final BigInteger auth, final String collection, final MediaIdCallback callback) {
		if (file == null) throw new IllegalArgumentException("file can not be null.");
		if (auth == null) throw new IllegalArgumentException("auth can not be null, use 0 instead.");
		if (callback == null) throw new IllegalArgumentException("callback can not be null.");
		this.action = Action.ID;
		this.file = file;
		this.auth = auth;
		this.collection = collection;
		this.callback = callback;
		this.newFileData = null;
		this.genericCallback = null;
	}

	public FileTask(final File file) {
		this.action = Action.GONE;
		this.file = file;
		this.auth = null;
		this.collection = null;
		this.callback = null;
		this.newFileData = null;
		this.genericCallback = null;
	}

	public FileTask(final Runnable callback) {
		this.action = null;
		this.file = null;
		this.auth = null;
		this.collection = null;
		this.callback = null;
		this.newFileData = null;
		this.genericCallback = callback;
	}

	private FileTask(
			final Action action,
			final File file,
			final BigInteger auth,
			final String collection,
			final MediaIdCallback callback,
			final FileData newFileData,
			final Runnable genericCallback) {
		this.action = action;
		this.file = file;
		this.auth = auth;
		this.collection = collection;
		this.callback = callback;
		this.newFileData = newFileData;
		this.genericCallback = genericCallback;
	}

	public Action getAction() {
		return this.action;
	}

	public File getFile() {
		return this.file;
	}

	public BigInteger getAuth() {
		return this.auth;
	}

	public String getCollection() {
		return this.collection;
	}

	public MediaIdCallback getCallback() {
		return this.callback;
	}

	public Runnable getGenericCallback() {
		return this.genericCallback;
	}

	public FileData getNewFileData() {
		return this.newFileData;
	}

	public FileTask withNewFileData(final FileData data) {
		return new FileTask(this.action, this.file, this.auth, this.collection, this.callback, data, this.genericCallback);
	}

	@Override
	public String toString() {
		return String.format("FileTask{%s, %s, %s, %s, %s}", this.action, this.file, this.auth, this.callback, this.genericCallback);
	}

}
