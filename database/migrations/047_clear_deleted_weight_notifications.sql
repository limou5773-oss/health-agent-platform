-- Remove measurement details from messages that reference deleted weight records.
UPDATE notifications n
LEFT JOIN weight_records latest_record ON latest_record.user_id=n.user_id
  AND CAST(latest_record.id AS CHAR)=SUBSTRING_INDEX(SUBSTRING_INDEX(n.event_key,':',2),':',-1)
LEFT JOIN weight_records previous_record ON previous_record.user_id=n.user_id
  AND CAST(previous_record.id AS CHAR)=SUBSTRING_INDEX(n.event_key,':',-1)
SET n.event_key=CONCAT('weight-deleted:',n.id),n.title='来源记录已删除',
  n.body='原体重变化消息已失效。',n.data_cutoff=NULL
WHERE n.kind='DATA_CHANGE' AND n.event_key LIKE 'weight:%'
  AND (latest_record.id IS NULL OR previous_record.id IS NULL);
