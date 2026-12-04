# 运动管理实施契约

对应需求 US08、AG06 和开发方案 6.4。实现步数、运动记录、每日步数目标、CSV 预览确认、计划任务关联和基于活动数据的运动计划草稿。沿用 JWT、Java 三层、MyBatis XML 和业务编号逻辑关联。

## 生成运动计划

在「个人档案」开启 AI 总授权和活动授权，再在「健康助手」选择「制定运动计划」。填写运动目标、历史分析日期和计划执行日期，可分别选择步数与运动来源。Java 返回选定日期的逐日统计、单位、来源与覆盖，健康助手依据实际活动记录和档案中的可用时间、限制及运动偏好生成待确认草稿。活动记录缺失或来源冲突时，补录数据或选择来源后继续原任务。日记背景沿用独立授权和任务勾选。

用户编辑并确认后，计划才进入「我的计划」，可继续关联运动记录、打卡与复盘。更正或删除分析周期内的活动记录会清除关联任务的分析、草稿和检查点。已有库执行 `database/migrations/040_activity_plan_tasks.sql`，新库使用当前 `database/schema.sql`。

## 统计与业务约定

- 步数记录包含startTime、endTime、steps（非负整数）、mode（CUMULATIVE或DELTA）、sourceName及note。日期为开始日期；区间至少1秒，须在同一本地日期内，可恰好结束于次日零点。CUMULATIVE必须从当日零点开始。
- 手抄微信运动等应用显示的总步数时，选择「当天累计步数」，填写记录日期、查看步数的截至时间和实际来源。页面用记录日期的零点作为开始时间。随后查看到新的累计值时可以按新的截至时间另记一条，同一来源在当天的统计使用最新快照。
- 每个用户、来源、日期只使用一种步数语义；混合累计与增量时返回409。累计快照取结束时间最新的一条，不将快照相加；增量区间不得重叠，首尾相接允许。更正快照通过修改原记录完成。
- 同一用户、来源、起止时间构成步数唯一记录；步数及mode均相同的重复导入行跳过，内容不同则提示冲突。数据库唯一约束和用户行锁保护写入。
- 统计时同一天出现多个步数来源且未指定sourceName，返回409 SOURCE_SELECTION_REQUIRED；每日保留实际采用的来源。没有记录的日期steps=null，真实零步为0；平均值按有记录日期计算。
- 每日步数目标由用户设置为正整数；未设置时dailyGoal、goalDays及goalRate=null，不生成默认健康目标。目标比例可超过100%，达标天数按实际记录及当前设置的目标计算，不保存历史目标版本。
- 运动记录包含 exerciseType、startTime、endTime、sourceName、note、可选 planItemId 及可选 repetitions。次数为正整数，留空表示未记录。时长由程序以秒计算为分钟，按开始日期归档。相同用户、起止时间、类型及来源不重复录入。
- 运动列表按开始日期归档；运动统计读取与所选日期窗口实际相交的记录，裁剪至窗口并在本地零点分割后计算每天的区间并集，避免跨日或重叠运动重复计时。每日recordCount为当天相交记录数，周期recordCount为窗口相交记录的不同编号数量。不同来源实际重叠且未选来源时返回409。运动与步数的来源筛选独立。
- 新增或变更运动的任务关联时，须选择本人、同开始日期、进行中计划的一项任务；列表显示关联任务及真实打卡状态。计划后来暂停或结束时，修改其他运动字段可保留同日原关联，不要求解除历史关系。保存或删除运动不自动改变打卡；用户单独使用既有打卡接口确认，暂停计划继续遵守既有打卡规则。

## API /api/activity

查询参数使用现有SleepQuery结构：page、pageSize、startDate、endDate、sourceName；统计要求起止日期必填且不超过366天。返回分页仍为{items,total,page,pageSize}，错误仍为{code,message}。

- GET /steps → Page<StepRecord>。
- POST /steps、PUT /steps/{id}：{startTime,endTime,steps,mode,sourceName,note} → StepRecord；DELETE /steps/{id} → 204。
- GET /steps/sources → string[]。
- GET /steps/statistics → {startDate,endDate,sourceName,periodDays,validDays,coverageRate,totalSteps,averageSteps,dailyGoal,goalDays,dataCutoff,daily:[{date,steps,sourceName,goalRate}]}。`dataCutoff` 为当前筛选下纳入统计的步数记录中最晚的区间结束时间，无记录时为 null。
- GET /goal → {dailySteps:number|null}；PUT /goal {dailySteps:正整数} → 相同结构。
- POST /step-imports/preview 接收 multipart file 和 format（默认 CSV，可选 APPLE_HEALTH、MI_FITNESS）。CSV 接收可选 timezone，默认档案时区。文件为 UTF-8，最多 10 MB、10000 行，表头为 `startTime,endTime,steps,mode,sourceName,note`。时间使用 ISO 本地时间或带 offset 的时间，转换到档案时区后按日期和步数语义校验。Mi Fitness 可传 `miFitnessSid`，出现多个来源时先返回候选，格式见[可穿戴设备导入](wearable-import.md)。
- APPLE_HEALTH 读取导出的 XML 或 ZIP，最多 100 MB、10000 条步数记录，沿用苹果健康 ZIP 展开上限及路径要求。每条 StepCount 样本按起止时间和 count 单位保存为 DELTA，来源保留原始 sourceName，备注保留原始偏移时间。转换到档案时区后，跨日或同来源区间重叠的样本在预览中标为无效。档案时区发生偏移切换或端点时间有歧义时提示改用 UTC 时区重新导入。[Apple HealthKit StepCount](https://developer.apple.com/documentation/healthkit/hkquantitytypeidentifier/stepcount)
- POST /step-imports/{id}/confirm → StepImportBatch；GET /step-imports → StepImportBatch[]；GET /step-imports/{id} → 本人指定批次。继续核对待确认批次时，恢复原行和有效记录时间范围，并按当前正式记录刷新重复标记及数量。新冲突返回 409 并提示行号。确认在事务内重新核对，同批确认幂等。确认后清理临时预览行，历史保留批次计数。
- StepImportBatch={id,status,importFormat,totalRows,skippedRows,validRows,invalidRows,duplicateRows,insertedRows,createdAt,rows?}。`totalRows` 为预览记录数，`skippedRows` 为苹果文件中的其他指标数，`duplicateRows` 是有效数的子集。无效行可查看原始步数，有效的苹果步数显示为规范整数。升级已有库需执行 `031_apple_step_import.sql`，历史批次默认标为 CSV。
- 预览返回 `firstStartTime` 和 `lastEndTime`，分别取有效行最早的开始时间和最晚的结束时间，包括有效重复行。无有效行时均为 null，批次确认和历史的这两个字段也为 null。
- CSV、苹果健康和 Mi Fitness 的步数预览均分批保存暂存行，保留批次内原行号、有效状态及错误原因，方便继续核对。
- GET /workouts → Page<Workout>；POST /workouts、PUT /workouts/{id}：{exerciseType,startTime,endTime,sourceName,note,planItemId:number|null} → Workout；DELETE /workouts/{id} → 204。
- GET /workouts/sources → string[]。
- GET /workouts/statistics → {startDate,endDate,sourceName,periodDays,validDays,coverageRate,totalMinutes,recordCount,daily:[{date,minutes:number|null,recordCount}]}。
- GET /plan-items?date=yyyy-MM-dd → [{id,planId,title,planTitle,date,completed}]，仅返回本人同日进行中计划的可关联项目。

StepRecord={id,startTime,endTime,activityDate,steps,mode,sourceName,note,corrected,createdAt}。保存更正时沿用原来源进行区间冲突核对，并标记 `corrected=true`。
Workout={id,exerciseType,startTime,endTime,activityDate,durationMinutes,sourceName,note,planItemId,planId,planItemTitle,planItemCompleted,planItemActive,createdAt}。未关联时，任务编号、标题及打卡结果为 null，planItemActive 为 false。计划暂停、结束或任务被修订替换时，保留历史关联和打卡状态，页面停止提供该任务的打卡入口。

## 实施顺序与验收分工

1. 后端、Mapper XML、新库表及004迁移：步数语义、统计、目标、导入事务、运动与计划归属。
2. 前端运动管理页：步数/运动双区、筛选分页、统计、目标、录入编辑删除、CSV模板预览确认、计划关联及显式打卡。
3. 核对接口与差异，运行Java打包、Vue类型检查和构建，更新README及实现状态并同步GitHub。

功能和真实数据验收由用户执行。Mi Fitness 步数按公开明细格式实现，实际型号和导出文件待验收。

新增校验仅对应步数整数与MySQL INT范围、累计/增量区间约定、字段长度、日期窗口和计划归属/状态。数据库保留索引、唯一约束、业务CHECK和事务；活动来源及运动类型按区分大小写与重音的规则保存，保持SQL来源身份与程序比较口径一致。没有新增重试、静默降级或通用异常包装。

2026年11月10日开发检查：Java `mvn -B -ntp -DskipTests package` 通过；前端 `npm run build`（vue-tsc与Vite）通过；ActivityMapper的29个映射方法与XML一致，新库与004迁移的五张活动表定义一致，差异空白检查通过。这些结果不代表真实数据库、设备文件或业务功能已验收。
