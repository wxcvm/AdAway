package org.adaway.db.dao;

import androidx.lifecycle.LiveData;
import androidx.paging.PagingSource;
import androidx.room.Dao;
import androidx.room.Delete;
import androidx.room.Insert;
import androidx.room.Query;
import androidx.room.Update;

import org.adaway.db.entity.HostListItem;
import org.adaway.db.entity.RuleListRow;

import java.util.List;
import java.util.Optional;

import static androidx.room.OnConflictStrategy.REPLACE;

/**
 * This interface is the DAO for {@link HostListItem} entities.
 *
 * @author Bruce BUJON (bruce.bujon(at)gmail(dot)com)
 */
@Dao
public interface HostListItemDao {
    @Insert(onConflict = REPLACE)
    void insert(HostListItem... item);

    @Insert(onConflict = REPLACE)
    void insert(List<HostListItem> items);

    @Update
    void update(HostListItem item);

    @Delete
    void delete(HostListItem item);

    @Query("DELETE FROM hosts_lists WHERE source_id = 1 AND host = :host")
    void deleteUserFromHost(String host);

    @Query("SELECT * FROM hosts_lists WHERE type = :type AND host LIKE :query AND ((:includeSources == 0 AND source_id == 1) || (:includeSources == 1)) GROUP BY host ORDER BY host ASC")
    PagingSource<Integer, HostListItem> loadList(int type, boolean includeSources, String query);

    @Query("SELECT h.* FROM hosts_lists h JOIN hosts_sources s ON h.source_id = s.id WHERE h.enabled = 1 AND s.enabled = 1 ORDER BY h.source_id, h.id LIMIT 500001")
    List<HostListItem> getEnabledRules();

    @Query("SELECT * FROM hosts_lists ORDER BY host ASC")
    List<HostListItem> getAll();

    // Browser filters: 0 all, 1 enabled, 2 disabled, 3 personal. Count and page
    // run in one read transaction. Do not GROUP BY host: source/scope identity matters.
    @Query("SELECT h.*, s.label AS source_label, s.url AS source_url, s.enabled AS source_enabled FROM hosts_lists h " +
            "JOIN hosts_sources s ON s.id = h.source_id WHERE h.type = :type " +
            "AND instr(lower(h.host), lower(:query)) > 0 " +
            "AND (:filter = 0 OR (:filter = 1 AND h.enabled = 1 AND s.enabled = 1) " +
            "OR (:filter = 2 AND (h.enabled = 0 OR s.enabled = 0)) OR (:filter = 3 AND h.source_id = 1)) " +
            "ORDER BY h.host, h.source_id, h.match_scope, h.id DESC LIMIT :limit OFFSET :offset")
    List<RuleListRow> browseRules(int type, String query, int filter, int limit, int offset);

    @Query("SELECT COUNT(*) FROM hosts_lists h JOIN hosts_sources s ON s.id = h.source_id " +
            "WHERE h.type = :type AND instr(lower(h.host), lower(:query)) > 0 " +
            "AND (:filter = 0 OR (:filter = 1 AND h.enabled = 1 AND s.enabled = 1) " +
            "OR (:filter = 2 AND (h.enabled = 0 OR s.enabled = 0)) OR (:filter = 3 AND h.source_id = 1))")
    int countBrowserRules(int type, String query, int filter);

    @Query("SELECT * FROM hosts_lists WHERE type = :type ORDER BY host ASC LIMIT :limit")
    List<HostListItem> getListByType(int type, int limit);

    // Export must not count disabled rows or disabled sources toward the native limit.
    @Query("SELECT DISTINCT h.host FROM hosts_lists h JOIN hosts_sources s ON h.source_id = s.id " +
            "WHERE h.type = 1 AND h.enabled = 1 AND s.enabled = 1 ORDER BY h.host LIMIT :limit")
    List<String> getEnabledExemptionHosts(int limit);

    /*
     * Rule search (the rules screen had no way to find a host in a list of
     * thousands). LIKE with a caller-supplied %pattern%; GROUP BY host keeps
     * the same de-duplication the paging query uses.
     */
    @Query("SELECT * FROM hosts_lists WHERE type = :type AND host LIKE :query GROUP BY host ORDER BY host ASC LIMIT :limit")
    List<HostListItem> searchByType(int type, String query, int limit);

    @Query("SELECT COUNT(DISTINCT host) FROM hosts_lists WHERE type = :type AND host LIKE :query")
    int countSearchByType(int type, String query);

    @Query("SELECT COUNT(*) FROM hosts_lists WHERE type = :type")
    int getCountByType(int type);

    @Query("SELECT * FROM hosts_lists WHERE source_id = 1")
    List<HostListItem> getUserList();

    @Query("SELECT id FROM hosts_lists WHERE host = :host AND source_id = 1 LIMIT 1")
    Optional<Integer> getHostId(String host);

    /*
     * BUG FIX (stats accuracy): these counters used to query hosts_lists
     * (the raw, per-source merged data). That over-reports what is really
     * in effect: hosts excluded by the allow-list were still counted as
     * "blocked", and a host blocked by one source but redirected by
     * another was counted in both categories. The counters now read from
     * host_entries — the exact table the generated hosts file is written
     * from after the dedup/allow/redirect sync — so the home screen
     * numbers match the file that is actually applied.
     */
    @Query("SELECT COUNT(*) FROM host_entries WHERE type = 0")
    LiveData<Integer> getBlockedHostCount();

    @Query("SELECT COUNT(DISTINCT host) FROM hosts_lists WHERE type = 1 AND enabled = 1")
    LiveData<Integer> getAllowedHostCount();

    @Query("SELECT COUNT(*) FROM host_entries WHERE type = 2")
    LiveData<Integer> getRedirectHostCount();

    @Query("DELETE FROM hosts_lists WHERE source_id = :sourceId")
    void clearSourceHosts(int sourceId);
}
