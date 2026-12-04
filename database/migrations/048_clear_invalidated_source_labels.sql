-- Clear retained source labels from artifacts whose personal content was already cleared.
UPDATE reports SET source_name=NULL
WHERE source_deleted=TRUE AND source_name IS NOT NULL;

UPDATE agent_tasks
SET source_name=NULL,step_source=NULL,workout_source=NULL,weight_source=NULL,heart_rate_source=NULL
WHERE status='CANCELLED' AND goal='源记录变更，原任务内容已清除'
  AND error IN ('源睡眠记录已变更，相关分析已失效','源日记已变更或授权已撤销，相关分析已失效',
    '源健康记录已变更，综合分析已失效','源活动记录已变更，任务内容已清除',
    '源打卡已撤销，会话内容已清除','前序分析已删除，追问内容已清除')
  AND (source_name IS NOT NULL OR step_source IS NOT NULL OR workout_source IS NOT NULL
    OR weight_source IS NOT NULL OR heart_rate_source IS NOT NULL);
