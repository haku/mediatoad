package mediatoad.rpc.server;

import java.util.Map;

import mediatoad.db.search.SortColumn;
import mediatoad.rpc.MediaToadProto.SortField;

public class EnumMapper {

	public static final Map<SortField, SortColumn> SORT_RPC_TO_MN = Map.of(
			SortField.FILE_PATH, SortColumn.FILE_PATH,
			SortField.DATE_ADDED, SortColumn.ADDED,
			SortField.DURATION, SortColumn.DURATION,
			SortField.FILE_SIZE, SortColumn.FILE_SIZE,
			SortField.LAST_PLAYED, SortColumn.LAST_PLAYED,
			SortField.PLAYBACK_STARTED, SortColumn.START_COUNT,
			SortField.PLAYBACK_COMPLETED, SortColumn.COMPLETE_COUNT);

}
