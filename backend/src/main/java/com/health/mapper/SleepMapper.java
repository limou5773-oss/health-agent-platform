package com.health.mapper;

import com.health.api.Requests.SleepQuery;
import com.health.model.Models.*;
import java.time.LocalDate;
import java.util.List;
import org.apache.ibatis.annotations.Param;

public interface SleepMapper {
  Long lockUser(Long userId);

  Integer goal(Long userId);

  void saveGoal(@Param("userId") Long userId, @Param("minutes") Integer minutes);

  List<SleepRecord> list(
      @Param("userId") Long userId, @Param("q") SleepQuery q, @Param("offset") int offset);

  long count(@Param("userId") Long userId, @Param("q") SleepQuery q);

  List<SleepRecord> range(
      @Param("userId") Long userId,
      @Param("start") LocalDate start,
      @Param("end") LocalDate end,
      @Param("source") String source);

  SleepRecord get(@Param("userId") Long userId, @Param("id") Long id);

  void insert(SleepRecord record);
  void insertImportRecords(@Param("records") List<SleepRecord> records);

  int update(SleepRecord record);

  int delete(@Param("userId") Long userId, @Param("id") Long id);

  List<String> sources(Long userId);

  void insertBatch(ImportBatch batch);

  void insertRows(@Param("batchId") Long batchId, @Param("rows") List<ImportRow> rows);
  void savePreviewDuplicates(ImportBatch batch);

  List<ImportBatch> batches(Long userId);

  ImportBatch batch(@Param("userId") Long userId, @Param("id") Long id);

  ImportBatch lockBatch(@Param("userId") Long userId, @Param("id") Long id);

  List<ImportRow> rows(Long batchId);
  List<String> existingImportKeys(@Param("userId") Long userId, @Param("batchId") Long batchId);

  void deleteRows(Long batchId);

  void confirmBatch(ImportBatch batch);
}
