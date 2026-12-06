package mediatoad.media;

import java.io.File;
import java.io.IOException;

public class Albums {

	protected static final String ALBUM_FILE_NAME = ".collection";

	public static boolean isAlbum(final File dir) throws IOException {
		if (dir == null) throw new IllegalArgumentException("dir is null.");
		if (!dir.exists() || !dir.isDirectory()) throw new IOException("Directory does not exist: " + dir.getAbsolutePath());

		final File file = new File(dir, ALBUM_FILE_NAME);
		return file.exists();
	}

}
