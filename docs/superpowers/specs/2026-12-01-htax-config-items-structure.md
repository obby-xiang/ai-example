# HTAX 配置项与字段结构

## 目的

本文汇总 HTAX 当前 27 个配置项目录及其字段结构，作为配置项模型讨论与确认的统一基线。目录按 `configItemOrder` 升序排列；字段结构保留用户提供的页签/子表划分，并为无导入模板的配置项给出明确标识的最小可用推导结构。

## 来源与边界

- 目录来源：用户提供的配置项目录 JSON，共 27 项。
- 字段来源：用户提供的《HTAX 配置项字段清单（简版）》。
- 当前目录模型仅采用 7 个字段：`configItemCode`、`configItemName`、`configItemDescription`、`configItemOrder`、`configItemLevel`、`configItemDeps`、`configKeyword`。
- `configItemDeps` 的值是依赖配置项编码；`null` 在本文表格中显示为“—”。目录 JSON 中的其他字段暂不进入当前模型。
- 16 个有导入模板的配置项，其页签、字段、必填性、枚举、条件和说明来自用户资料；字段英文仅用于转换为 `fieldCode`。
- 11 个无导入模板的配置项依据目录描述和依赖推导最小结构，均标注“推导结构，待确认”，不代表官方模板。
- `fieldCode` 使用 lowerCamelCase；去除空格、斜杠、括号、连字符、所有格符号等，保留字段语义，并保证同一 section 内唯一。原 Field 为“—”或仅含括号符号时，依据中文字段及说明补齐语义化编码。
- 类型统一为 `DATE yyyy-MM-dd`、`NUMBER`、`ENUM`、`STRING`。仅 Y/N 或资料明确给出的枚举使用 `ENUM`，其余文本使用 `STRING`。
- “主键”仅在资料明确说明业务唯一主键、唯一编码、不能重复，或字段明显是该记录的唯一编码时标“是”；普通必填字段不因此成为主键。作用域内唯一的编码在说明中保留其作用域。
- 资料明确写出“关联《某配置》”或明确关联某配置项时，在最后一列标注 `REFERENCE → 目标配置项编码`。仅写“关联编码”而未指明目标的，不推测目标；基础数据和快码来源只写入说明，不虚构配置项引用。

## 第一部分：配置项目录（27 项）

| 编码 | 名称 | 说明 | 顺序 | 层级 | 依赖编码 | 关键词 | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_010 | 计税交易事件类型配置 | 用于设置交易计税能够识别的税务交易事件类型，且控制不同类型对应的地址取值来源 | 10 | GLOBAL | — | 交易事件,事件类型,交易类型 | 推导待确认 |
| MERP_HTAX_SS_020 | 计税要素配置 | 用于设置税则匹配时需要使用的计税要素类型以及计税要素值 | 20 | COUNTRY | — | 计税要素,要素类型,要素值,交易方,行政区划,税区 | 用户提供 |
| MERP_HTAX_SS_030 | 计税单元配置 | 适用相同税法规则、相同注册地、相同配置信息、相同税务资质的管理单元组合 | 30 | TAX_UNIT | — | 计税单元,管理单元,税务单元,TU,公司,实体 | 用户提供 |
| MERP_HTAX_SS_040 | 税制配置 | 税制是国家以法律或法令形式确定的各种课税办法的总和 | 40 | TAX_UNIT | MERP_HTAX_SS_030 | 税制,税务制度,tax regime,课税办法 | 用户提供 |
| MERP_HTAX_SS_050 | 税种配置 | 税种分类名称，是指对一个法定税种的进一步细分 | 50 | TAX_UNIT | MERP_HTAX_SS_040 | 税种,税收种类,tax category,VAT,GST,增值税,消费税 | 用户提供 |
| MERP_HTAX_SS_060 | 税务属性配置 | 税务属性指对税率的分类，例如：高税率、标准税率、低税率 | 60 | TAX_UNIT | MERP_HTAX_SS_050 | 税务属性,税率属性,高税率,标准税率,低税率,税率分类 | 用户提供 |
| MERP_HTAX_SS_070 | 税务管辖区配置 | 税务管辖区是指征税机关有权受理纳税的辖区范围 | 70 | TAX_UNIT | MERP_HTAX_SS_050 | 税务管辖区,管辖区,jurisdiction,征税辖区 | 用户提供 |
| MERP_HTAX_SS_080 | 抵扣税码配置 | 代表进项税额可抵扣的比率 | 80 | TAX_UNIT | MERP_HTAX_SS_050 | 抵扣税码,可抵扣,进项税,recoverable,抵扣比率,进项抵扣 | 用户提供 |
| MERP_HTAX_SS_090 | 税码配置 | 税码指用于识别特定国家特定业务场景下适用税率的唯一编码 | 90 | TAX_UNIT | MERP_HTAX_SS_070 | 税码,税率码,tax code,税率,业务税率 | 用户提供 |
| MERP_HTAX_SS_100 | 税决定码配置 | 税决定码作为计税要素的其中一种特殊的要素，基于单个税码或多个税码维护税决定码 | 100 | TAX_UNIT | MERP_HTAX_SS_030 | 税决定码,决定码,determination code,税码组合 | 用户提供 |
| MERP_HTAX_SS_110 | 计税公式配置 | 计税公式用于设定税额计算过程中的方法或公式 | 110 | TAX_UNIT | MERP_HTAX_SS_030 | 计税公式,计算公式,formula,税额计算,计算方法 | 推导待确认 |
| MERP_HTAX_SS_115 | 值集配置 | 自定义值集，用于映射集配置时可通过选定值集限制映射来源或目标值的范围 | 115 | GLOBAL | — | 值集,自定义值集,value set,映射范围 | 推导待确认 |
| MERP_HTAX_SS_120 | 映射集配置 | 映射集可用于设定计税要素转换规则 | 120 | GLOBAL | MERP_HTAX_SS_020 | 映射集,mapping set,映射,要素转换,值映射 | 用户提供 |
| MERP_HTAX_SS_130 | 税则推导条件配置 | 推导条件是税则配置的前提，可以设定各类计税要素的匹配条件 | 130 | GLOBAL | MERP_HTAX_SS_020 | 推导条件,税则条件,condition,匹配条件,计税要素条件 | 用户提供 |
| MERP_HTAX_SS_140 | 税则配置 | 税则是指依照标准计税引擎的计税规则，推导税码或计算税金的通用规则 | 140 | TAX_UNIT | MERP_HTAX_SS_130 | 税则,tax rule,推导规则,税码推导,税金计算 | 用户提供 |
| MERP_HTAX_SS_150 | 例外税率配置 | 例外税率通常指在特定条件下适用的特殊税率 | 150 | TAX_UNIT | MERP_HTAX_SS_090 | 例外税率,特殊税率,exception rate,特殊场景税率 | 推导待确认 |
| MERP_HTAX_SS_180 | 税区类型配置 | 税制所属的区域类型，类型包括国家地区、税务区域 | 160 | GLOBAL | — | 税区类型,行政区划,税区,区域类型 | 用户提供 |
| MERP_HTAX_SS_190 | 税区配置 | 在税区类型下配置具体的行政区划地址 | 170 | GLOBAL | MERP_HTAX_SS_180 | 税区,tax zone,区域,行政区划地址 | 用户提供 |
| MERP_HTAX_SS_200 | 涉税要素结构配置 | 用户自定义涉税要素是指可以为不同计税单元自定义统一的进项或销项涉税要素结构 | 180 | TAX_UNIT | MERP_HTAX_SS_030 | 涉税要素,进项,销项,进项要素,销项要素 | 推导待确认 |
| MERP_HTAX_SS_210 | 税务扩展类型配置 | 用于设定纳税人向税务机关提交的、用于计算和缴纳应纳税款相关资料需要使用的信息 | 190 | TAX_UNIT | MERP_HTAX_SS_050 | 税务扩展,纳税申报,attribute,申报信息,税务信息 | 用户提供 |
| MERP_HTAX_SS_220 | 税务地址别名配置 | 地址别名是指对某个地址的约定俗成的替代名称或简化称呼 | 200 | GLOBAL | — | 地址别名,税务地址,address alias,地址简称 | 推导待确认 |
| MERP_HTAX_SS_230 | 税务日历配置 | 记录与税务申报相关的重要日期期间，用于累进税率 | 210 | GLOBAL | — | 税务日历,申报周期,calendar,申报日期,期间 | 推导待确认 |
| MERP_HTAX_SS_240 | 通用要素原子服务配置 | 对于无法通过映射集转换的场景，可以通过通用要素转换服务进行更灵活的转换 | 220 | GLOBAL | — | 原子服务,通用要素服务,atomic service,灵活转换 | 推导待确认 |
| MERP_HTAX_SS_250 | 通用要素转换服务出入口配置 | 用于设定一种类型的通用要素转换服务参数，可灵活定义服务出入口 | 230 | GLOBAL | — | 转换服务,服务出入口,service entry,服务参数 | 推导待确认 |
| MERP_HTAX_SS_260 | 通用要素转换服务规则配置 | 通用要素转换服务中可配置一个或多个转换规则 | 240 | GLOBAL | — | 转换规则,服务规则,conversion rule,服务转换 | 推导待确认 |
| MERP_HTAX_SS_160 | 计税要素转换规则配置 | 计税要素转换规则通常指在税务计算中，将不同形式的计税要素进行转换或调整 | 250 | GLOBAL | MERP_HTAX_SS_260 | 转换规则,要素转换,转换调整 | 推导待确认 |
| MERP_HTAX_SS_170 | 计税要素转换场景配置 | 一类特殊计税要素转换规则的集合 | 260 | TAX_UNIT | MERP_HTAX_SS_160 | 转换场景,要素转换场景,场景配置 | 用户提供 |

## 第二部分：配置项字段结构（27 项）

### 1. MERP_HTAX_SS_010 — 计税交易事件类型配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_010 | 计税交易事件类型配置 | 用于设置交易计税能够识别的税务交易事件类型，且控制不同类型对应的地址取值来源 | 10 | GLOBAL | — | 交易事件,事件类型,交易类型 | **推导结构，待确认** |

#### 计税交易事件类型（TAX_TRANSACTION_EVENT_TYPE）— 推导结构，待确认

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 税务交易事件类型编码 | `transactionEventTypeCode` | 是 | STRING | 是 | 推导的交易事件类型唯一编码 |
| 2 | 税务交易事件类型名称 | `transactionEventTypeName` | 是 | STRING | 否 | 名称 |
| 3 | 地址取值来源 | `addressValueSource` | 是 | STRING | 否 | 控制该事件类型对应的地址取值来源；具体取值形式待确认 |
| 4 | 描述 | `description` | 否 | STRING | 否 | 描述说明 |
| 5 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |

### 2. MERP_HTAX_SS_020 — 计税要素配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_020 | 计税要素配置 | 用于设置税则匹配时需要使用的计税要素类型以及计税要素值 | 20 | COUNTRY | — | 计税要素,要素类型,要素值,交易方,行政区划,税区 | 用户提供 |

#### 计税要素类型（TAX_FACTOR_TYPE）

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 计税要素类型编码 | `taxDeterminationFactorTypeCode` | 是 | STRING | 是 | 业务唯一主键，新建不能重复（如“交易方”“行政区划”“税区”等） |
| 2 | 计税要素编码 | `taxDeterminationFactorCode` | 是 | STRING | 是 | 同一计税要素类型下唯一 |
| 3 | 计税要素名称 | `taxDeterminationFactorName` | 是 | STRING | 否 | 名称 |
| 4 | 计税要素描述 | `taxDeterminationFactorDescription` | 否 | STRING | 否 | 描述说明 |
| 5 | 国家地区编码 | `territoryCode` | 否 | STRING | 否 | 基础数据「国家地区」（系统管理-基础数据管理-国家地区） |
| 6 | 进销项 | `inputOrOutput` | 否 | ENUM | 否 | 进项 / 销项（`Input` / `Output`） |

#### 计税要素值（TAX_FACTOR_VALUE）

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 计税要素编码 | `taxDeterminationFactorCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_020；关联《计税要素配置》 |
| 2 | 层级 | `level` | 是 | NUMBER | 否 | 计税要素值层级（用于父子级联） |
| 3 | 计税要素值编码全称 | `concatenatedDeterminationFactorValueCode` | 是 | STRING | 否 | — |
| 4 | 计税要素值名称全称 | `concatenatedDeterminationFactorValueName` | 是 | STRING | 否 | — |
| 5 | 计税要素值描述 | `taxDeterminationValueDescription` | 否 | STRING | 否 | 描述说明 |
| 6 | 国家地区编码 | `territoryCode` | 否 | STRING | 否 | 基础数据「国家地区」（系统管理-基础数据管理-国家地区） |
| 7 | 进销项 | `inputOrOutput` | 否 | ENUM | 否 | 进项 / 销项（`Input` / `Output`） |
| 8 | 计税要素值生效日期 | `effectiveDate` | 是 | DATE yyyy-MM-dd | 否 | — |
| 9 | 计税要素值失效日期 | `disableDate` | 否 | DATE yyyy-MM-dd | 否 | — |

### 3. MERP_HTAX_SS_030 — 计税单元配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_030 | 计税单元配置 | 适用相同税法规则、相同注册地、相同配置信息、相同税务资质的管理单元组合 | 30 | TAX_UNIT | — | 计税单元,管理单元,税务单元,TU,公司,实体 | 用户提供 |

#### 计税单元基本信息（TAX_UNIT_BASIC_INFORMATION）

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 计税单元编码 | `taxUnitCode` | 是 | STRING | 是 | 业务唯一主键，不能重复；脱敏验收数据统一使用四位数字编码 `0001` 至 `0500`，按字符串保留前导零 |
| 2 | 计税单元名称 | `taxUnitName` | 是 | STRING | 否 | 名称 |
| 3 | 计税单元别名 | `taxUnitNameAlias` | 否 | STRING | 否 | — |
| 4 | 国家地区编码 | `territoryCode` | 是 | STRING | 否 | 基础数据「国家地区」（系统管理-基础数据管理-国家地区） |
| 5 | 税币 | `taxCurrencyCode` | 是 | STRING | 否 | 币种代码，如 RMB/CNY |
| 6 | 计税单元生效日期 | `taxUnitEffectiveDate` | 是 | DATE yyyy-MM-dd | 否 | — |
| 7 | 计税单元失效日期 | `taxUnitDisableDate` | 否 | DATE yyyy-MM-dd | 否 | — |
| 8 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |
| 9 | 分配管理单元编码 | `unitCode` | 是 | STRING | 否 | 同一管理单元在同一有效期只能属于一个计税单元 |
| 10 | 分配管理单元生效日期 | `unitCodeEffectiveDate` | 是 | DATE yyyy-MM-dd | 否 | — |
| 11 | 分配管理单元失效日期 | `unitCodeDisableDate` | 否 | DATE yyyy-MM-dd | 否 | — |

#### 计税单元配置项（TAX_UNIT_PROFILE）

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 计税单元编码 | `taxUnitCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_030；关联《计税单元配置》 |
| 2 | 配置项类型 | `profile` | 是 | STRING | 否 | 来源于快码 TAX_PROFILE，可用编码或名称导入（如“税金金额容差”“是否默认供应商ITX税决定码”） |
| 3 | 配置值 | `profileValue` | 是 | STRING | 否 | — |
| 4 | 配置描述 | `profileDescription` | 否 | STRING | 否 | 描述说明 |
| 5 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |

#### 计税单元资质信息（TAX_UNIT_QUALIFICATION）

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 计税单元编码 | `taxUnitCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_030；关联《计税单元配置》 |
| 2 | 税务资质类型编码 | `taxQualificationTypeCode` | 是 | STRING | 否 | 取自计税要素类型为「交易方」的计税要素 |
| 3 | 税务资质编码 | `taxQualificationCode` | 是 | STRING | 否 | 取自与计税单元同国家地区、当前有效的计税要素值 |
| 4 | 生效日期 | `effectiveDate` | 是 | DATE yyyy-MM-dd | 否 | — |
| 5 | 失效日期 | `disableDate` | 否 | DATE yyyy-MM-dd | 否 | — |

#### 计税单元开关配置（TAX_UNIT_CALCULATION_OPTION）

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 计税单元编码 | `taxUnitCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_030；关联《计税单元配置》 |
| 2 | 业务系统 | `system` | 是 | STRING | 否 | 业务系统标识 |
| 3 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |
| 4 | 业务场景编码 | `scenarioCode` | 否 | STRING | 否 | 关联编码；目标未在资料中明确 |
| 5 | 自动计税标识 | `autoTaxCalculation` | 是 | ENUM | 否 | `Y` / `N` |
| 6 | 税务体系类型 | `taxSystemType` | 是 | ENUM | 否 | 间接税 / 代扣税（`ITX` / `WHT`） |
| 7 | 行-主体选项控制类型 | `lineControlType` | 是 | STRING | 否 | 行级控制类型 |
| 8 | 行-描述 | `lineDescription` | 否 | STRING | 否 | 描述说明 |
| 9 | 行-值信息 | `lineValue` | 是 | STRING | 否 | 行级控制取值，下拉来源依控制类型而定 |
| 10 | 行-有效标识 | `lineEnableFlag` | 是 | ENUM | 否 | `Y` / `N` |
| 11 | 行-必填标识 | `lineMandatoryFlag` | 是 | ENUM | 否 | `Y` / `N` |

### 4. MERP_HTAX_SS_040 — 税制配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_040 | 税制配置 | 税制是国家以法律或法令形式确定的各种课税办法的总和 | 40 | TAX_UNIT | MERP_HTAX_SS_030 | 税制,税务制度,tax regime,课税办法 | 用户提供 |

#### 税制（TAX_REGIME）

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 税制编码 | `taxRegimeCode` | 是 | STRING | 是 | 业务唯一主键，新建不能重复 |
| 2 | 税制名称 | `taxRegimeName` | 是 | STRING | 否 | 名称 |
| 3 | 税务体系类型 | `taxSystemType` | 是 | ENUM | 否 | 间接税 / 代扣税（`ITX` / `WHT`） |
| 4 | 税区分类 | `taxZoneClass` | 是 | ENUM | 否 | 行政区划 / 税区（`Admin Division` / `Tax Zone`） |
| 5 | 国家地区编码 | `territoryCode` | 否（条件必填） | STRING | 否 | 税区分类=行政区划时必填 |
| 6 | 税区类型编码 | `taxZoneTypeCode` | 否（条件必填） | STRING | 否 | 税区分类=税区时必填 |
| 7 | 税区编码 | `taxZoneCode` | 否（条件必填） | STRING | 否 | 税区分类=税区时必填 |
| 8 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |
| 9 | 计税单元编码 | `taxUnitCode` | 是 | STRING | 否 | 同一计税单元在同一时点只能分配至一个税制 |
| 10 | 计税单元生效日期 | `effectiveDate` | 是 | DATE yyyy-MM-dd | 否 | — |
| 11 | 计税单元失效日期 | `disableDate` | 否 | DATE yyyy-MM-dd | 否 | — |

### 5. MERP_HTAX_SS_050 — 税种配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_050 | 税种配置 | 税种分类名称，是指对一个法定税种的进一步细分 | 50 | TAX_UNIT | MERP_HTAX_SS_040 | 税种,税收种类,tax category,VAT,GST,增值税,消费税 | 用户提供 |

#### 税种（TAX_CATEGORY）

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 税种编码 | `taxCategoryCode` | 是 | STRING | 是 | 业务唯一主键，新建不能重复 |
| 2 | 税种名称 | `taxCategoryName` | 是 | STRING | 否 | 名称 |
| 3 | 税务体系类型 | `taxSystemType` | 是 | ENUM | 否 | 间接税 / 代扣税（`ITX` / `WHT`）；代扣税时抵销税标识与可抵扣标识必须为 `N` |
| 4 | 计税单元编码 | `taxUnitCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_030；关联《计税单元配置》 |
| 5 | 税制编码 | `taxRegimeCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_040；关联《税制配置》 |
| 6 | 税种类型 | `taxCategoryType` | 是 | STRING | 否 | 快码取值，如：增值税 / 抵销税 / 代扣所得税（VAT / Reverse Charge / WHT Income Tax） |
| 7 | 税种所属区域类型 | `taxCategoryBelongingTaxZoneClass` | 是 | ENUM | 否 | 行政区划 / 税区（`Admin Division` / `Tax Zone`） |
| 8 | 行政区划类别 | `adminDivisionCategory` | 否 | ENUM | 否 | 国家地区 / 州\|省 / 城市 / 乡镇 / 街道（`Territory` / `State\|Province` / `City` / `County` / `Street`） |
| 9 | 父级行政区划类别 | `parentAdminDivisionCategory` | 否 | ENUM | 否 | 国家地区 / 州\|省 / 城市 / 乡镇 / 街道 |
| 10 | 父级行政区划编码 | `parentAdminDivisionCode` | 否 | STRING | 否 | 依父级行政区划类别填写对应编码（类别=国家地区时填国家地区编码） |
| 11 | 税区类型编码 | `taxZoneType` | 否 | STRING | 否 | REFERENCE → MERP_HTAX_SS_180；关联《税区类型配置》 |
| 12 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |
| 13 | 税币 | `taxCurrencyCode` | 是 | STRING | 否 | 币种代码，如 CNY；仅中文模板提供该列（原 Field 为“—”，fieldCode 按同名字段语义补齐） |
| 14 | 税币精度 | `taxCurrencyPrecision` | 是 | NUMBER | 否 | 小数位数 |
| 15 | 税币汇率类型 | `taxExchangeRateType` | 是 | STRING | 否 | 汇率类型，如 Corporate |
| 16 | 计税舍入层级 | `roundingRuleLevel` | 是 | ENUM | 否 | 交易头 / 交易行（`Header` / `Line`） |
| 17 | 计税舍入规则 | `roundingRule` | 是 | ENUM | 否 | 四舍五入 / 向上取整 / 向下取整（`Nearest` / `Up` / `Down`） |
| 18 | 复合计税优先级 | `compoundPrecedence` | 是 | NUMBER | 否 | 正整数，控制复合计税顺序 |
| 19 | 例外税率标识 | `exceptionFlag` | 是 | ENUM | 否 | `Y` / `N`；为 `Y` 时可维护例外税率，REFERENCE → MERP_HTAX_SS_150 |
| 20 | 抵销税标识 | `offsetTaxFlag` | 是 | ENUM | 否 | `Y` / `N` |
| 21 | 可抵扣标识 | `recoverableFlag` | 是 | ENUM | 否 | `Y` / `N` |
| 22 | 计税日期 | `taxDeterminationDate` | 是 | ENUM | 否 | 交易日期 / 签约日期 / 发票接收日期 / 交易会计日期 / 交付日期（`Transaction Date` / `Sign Date` / `Invoice Received Date` / `Accounting Date` / `Deliver Date`） |
| 23 | 阈值控制层级 | `thresholdControlLevel` | 否 | ENUM | 否 | 示例：不适用阈值控制 / `NA` |
| 24 | 税组标识 | `taxGroupFlag` | 是 | ENUM | 否 | `Y` / `N`；仅英文模板提供该列（Tax Group Flag） |
| 25 | 价内税标识 | `taxIncludedInPriceFlag` | 否 | ENUM | 否 | `Y` / `N` |
| 26 | 税适用性标识 | `applicabilityRuleFlag` | 否 | ENUM | 否 | `Y` / `N` |
| 27 | 税基税控 | `taxableControl` | 否 | STRING | 否 | 税基税则/税基控制编码，如 STANDARD_TAXABLE_BASIS |
| 28 | 税金税控 | `taxControl` | 否 | STRING | 否 | 税金税则/计算方法编码，如 STANDARD_TAX_CALCULATION；REFERENCE → MERP_HTAX_SS_110（关联计税公式配置） |

#### 阈值控制信息（THRESHOLD_CONTROL_INFORMATION）

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 税种编码 | `taxCategoryCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_050；关联《税种配置》 |
| 2 | 阈值基准 | `thresholdBasisType` | 是 | STRING | 否 | 阈值计算基准类型 |
| 3 | 税务日历编码 | `taxCalendarCode` | 否 | STRING | 否 | REFERENCE → MERP_HTAX_SS_230；关联《税务日历配置》 |
| 4 | 阈值类型 | `thresholdType` | 是 | STRING | 否 | — |
| 5 | 最小值 | `minimumValue` | 否 | NUMBER | 否 | — |
| 6 | 最大值 | `maximumValue` | 否 | NUMBER | 否 | — |
| 7 | 阈值应税基准 | `thresholdTaxableBasisType` | 否 | STRING | 否 | — |
| 8 | 生效日期 | `effectiveDate` | 是 | DATE yyyy-MM-dd | 否 | — |
| 9 | 失效日期 | `disableDate` | 否 | DATE yyyy-MM-dd | 否 | — |

#### 税扩展信息（TAX_ATTRIBUTE_INFO）

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 税种编码 | `taxCategoryCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_050；关联《税种配置》 |
| 2 | 税务扩展类型编码 | `taxAttributeTypeCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_210；关联《税务扩展类型配置》 |
| 3 | 税务扩展编码 | `taxAttributeCode` | 是 | STRING | 否 | 关联编码；目标未在资料中明确 |
| 4 | 税务扩展描述 | `taxAttributeDescription` | 否 | STRING | 否 | 描述说明 |
| 5 | 生效日期 | `effectiveDate` | 是 | DATE yyyy-MM-dd | 否 | — |
| 6 | 失效日期 | `disableDate` | 否 | DATE yyyy-MM-dd | 否 | — |

### 6. MERP_HTAX_SS_060 — 税务属性配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_060 | 税务属性配置 | 税务属性指对税率的分类，例如：高税率、标准税率、低税率 | 60 | TAX_UNIT | MERP_HTAX_SS_050 | 税务属性,税率属性,高税率,标准税率,低税率,税率分类 | 用户提供 |

#### 税务属性（TAX NATURE）

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 税务属性编码 | `taxNatureCode` | 是 | STRING | 是 | 同一税种下不能重复 |
| 2 | 税务属性名称 | `taxNatureName` | 是 | STRING | 否 | 名称 |
| 3 | 税务体系类型 | `taxSystemType` | 是 | STRING | 否 | — |
| 4 | 计税单元编码 | `taxUnitCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_030；关联《计税单元配置》 |
| 5 | 税制编码 | `taxRegimeCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_040；关联《税制配置》 |
| 6 | 税种编码 | `taxCategoryCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_050；关联《税种配置》 |
| 7 | 默认税务属性标识 | `defaultNatureFlag` | 是 | ENUM | 否 | `Y` / `N`；同一税种下有效税务属性只能设置一个默认 |
| 8 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |

### 7. MERP_HTAX_SS_070 — 税务管辖区配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_070 | 税务管辖区配置 | 税务管辖区是指征税机关有权受理纳税的辖区范围 | 70 | TAX_UNIT | MERP_HTAX_SS_050 | 税务管辖区,管辖区,jurisdiction,征税辖区 | 用户提供 |

#### 税务管辖区（TAX_JURISDICTION）

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 税务管辖区编码 | `taxJurisdictionCode` | 是 | STRING | 是 | 同一税种下不能重复 |
| 2 | 税务管辖区名称 | `taxJurisdictionName` | 是 | STRING | 否 | 名称 |
| 3 | 税务体系类型 | `taxSystemType` | 是 | STRING | 否 | — |
| 4 | 计税单元编码 | `taxUnitCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_030；关联《计税单元配置》 |
| 5 | 税制编码 | `taxRegimeCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_040；关联《税制配置》 |
| 6 | 税种编码 | `taxCategoryCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_050；关联《税种配置》 |
| 7 | 税务管辖区所属区域类型 | `taxJurisdictionBelongingTaxZoneClass` | 是 | ENUM | 否 | 行政区划 / 税区（`Admin Division` / `Tax Zone`），需与税种一致 |
| 8 | 行政区划编码 | `adminDivisionCode` | 否（条件必填） | STRING | 否 | 区域类型=行政区划时必填 |
| 9 | 税区编码 | `taxZoneCode` | 否（条件必填） | STRING | 否 | 区域类型=税区时必填 |
| 10 | 默认税务管辖区标识 | `defaultJurisdictionFlag` | 是 | ENUM | 否 | `Y` / `N`；同一税种下的行政区划只能设置一个默认税务管辖区 |
| 11 | 优先级 | `precedenceLevel` | 是 | NUMBER | 否 | 数值，越小优先级越高 |
| 12 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |

### 8. MERP_HTAX_SS_080 — 抵扣税码配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_080 | 抵扣税码配置 | 代表进项税额可抵扣的比率 | 80 | TAX_UNIT | MERP_HTAX_SS_050 | 抵扣税码,可抵扣,进项税,recoverable,抵扣比率,进项抵扣 | 用户提供 |

#### 抵扣税码（RECOVERABLE_TAX_RATE_CODE）

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 抵扣税码编码 | `recoverableTaxRateCode` | 是 | STRING | 是 | 同一税种下不能重复 |
| 2 | 抵扣税码名称 | `recoverableTaxRateCodeName` | 是 | STRING | 否 | 名称 |
| 3 | 计税单元编码 | `taxUnitCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_030；关联《计税单元配置》 |
| 4 | 税制编码 | `taxRegimeCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_040；关联《税制配置》 |
| 5 | 税种编码 | `taxCategoryCode` | 是 | STRING | 否 | 须为可抵扣标识为 `Y` 的税种 |
| 6 | 默认抵扣税码标识 | `defaultRecoverableFlag` | 是 | ENUM | 否 | `Y` / `N`；同一税种下只能存在唯一一个有效的默认抵扣税码 |
| 7 | 抵扣税码有效标识 | `recoverableTaxRateCodeEnableFlag` | 是 | ENUM | 否 | `Y` / `N` |
| 8 | 抵扣比率 | `recoverableRate` | 是 | NUMBER | 否 | 数字（0~100）；同一抵扣税码同一时间只能存在一个有效抵扣比率 |
| 9 | 抵扣率有效标识 | `recoverableRateEnableFlag` | 是 | ENUM | 否 | `Y` / `N` |
| 10 | 生效日期 | `effectiveDate` | 是 | DATE yyyy-MM-dd | 否 | — |
| 11 | 失效日期 | `disableDate` | 否 | DATE yyyy-MM-dd | 否 | — |
| 12 | 抵扣比率描述 | `recoverableRateDescription` | 否 | STRING | 否 | 描述说明 |

### 9. MERP_HTAX_SS_090 — 税码配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_090 | 税码配置 | 税码指用于识别特定国家特定业务场景下适用税率的唯一编码 | 90 | TAX_UNIT | MERP_HTAX_SS_070 | 税码,税率码,tax code,税率,业务税率 | 用户提供 |

> 本配置项导入模板仅英文包提供，中文字段名为依据字段语义的翻译；以下各页签均保留这一来源边界。

#### 税码（TAX_RATE_CODE）

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 税码编码 | `taxRateCode` | 是 | STRING | 是 | 同一税种下不能重复 |
| 2 | 税码名称 | `taxRateCodeName` | 是 | STRING | 否 | 名称 |
| 3 | 税务体系类型 | `taxSystemType` | 是 | ENUM | 否 | 间接税 / 代扣税（`ITX` / `WHT`） |
| 4 | 税制编码 | `taxRegimeCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_040；关联《税制配置》 |
| 5 | 计税单元编码 | `taxUnitCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_030；关联《计税单元配置》 |
| 6 | 税种编码 | `taxCategoryCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_050；关联《税种配置》 |
| 7 | 税务属性编码 | `taxNatureCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_060；关联《税务属性配置》 |
| 8 | 税务管辖区编码 | `taxJurisdictionCode` | 否 | STRING | 否 | REFERENCE → MERP_HTAX_SS_070；关联《税务管辖区配置》 |
| 9 | 进销项 | `inputOrOutput` | 是 | ENUM | 否 | 进项 / 销项（`Input` / `Output`） |
| 10 | 计税时点 | `taxPointBasis` | 是 | ENUM | 否 | 发票 / 支付（`Invoice` / `Payment`） |
| 11 | 税率类型 | `taxRateType` | 是 | ENUM | 否 | 示例：百分比（`Percentage`） |
| 12 | 价内税标识 | `inclusiveTaxFlag` | 是 | ENUM | 否 | `Y` / `N` |
| 13 | 税码行配置类型 | `taxLineConfigType` | 是 | ENUM | 否 | 允许税率调整 / 允许税基调整 / 不允许调整（`Allow Tax Rate Adjust` / `Allow Tax Basis Adjust` / `Not Allow Adjust`） |
| 14 | 默认抵扣税码编码 | `defaultRecoverableTaxRateCode` | 否 | STRING | 否 | 税种可抵扣标识为 `Y` 时可填，须为同税种下的抵扣税码 |
| 15 | 抵销税种编码 | `offsetTaxCategoryCode` | 否 | STRING | 否 | 抵销税对应的税种 |
| 16 | 抵销税码编码 | `offsetTaxRateCode` | 否 | STRING | 否 | 抵销税对应的税码 |
| 17 | 默认税码标识 | `defaultTaxRateCodeFlag` | 是 | ENUM | 否 | `Y` / `N` |
| 18 | 税码有效标识 | `taxRateCodeEnableFlag` | 是 | ENUM | 否 | `Y` / `N` |
| 19 | 交易适用标识 | `useForTransactionFlag` | 是 | ENUM | 否 | `Y` / `N` |
| 20 | 分期依据类型 | `scheduleBasisType` | 否 | STRING | 否 | 分期计税依据类型 |
| 21 | 税务日历编码 | `taxCalendarCode` | 否 | STRING | 否 | REFERENCE → MERP_HTAX_SS_230；关联《税务日历配置》，用于分期/累进场景 |
| 22 | 总税基适用单一税率标识 | `applySingleRateOnTotalTaxableBasis` | 否 | ENUM | 否 | `Y` / `N` |
| 23 | 自动创建税决定码标识 | `automaticallyCreateTaxDeterminationCode` | 否 | ENUM | 否 | `Y` / `N` |
| 24 | 税率 | `taxRate` | 是 | NUMBER | 否 | 一个税码同一时间只能有一个有效税率 |
| 25 | 税率有效标识 | `taxRateEnableFlag` | 是 | ENUM | 否 | `Y` / `N` |
| 26 | 生效日期 | `effectiveDate` | 是 | DATE yyyy-MM-dd | 否 | — |
| 27 | 失效日期 | `disableDate` | 否 | DATE yyyy-MM-dd | 否 | — |
| 28 | 税率描述 | `taxRateDescription` | 否 | STRING | 否 | 描述说明 |

#### 阈值控制信息（THRESHOLD_CONTROL_INFORMATION）

> 该页签仅英文包提供，中文字段名为依据字段语义的翻译。

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 税码编码 | `taxRateCode` | 是 | STRING | 否 | 关联编码；目标未在资料中明确 |
| 2 | 税种编码 | `taxCategoryCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_050；关联《税种配置》 |
| 3 | 阈值基准 | `thresholdBasisType` | 是 | STRING | 否 | — |
| 4 | 税务日历编码 | `taxCalendarCode` | 否 | STRING | 否 | REFERENCE → MERP_HTAX_SS_230；关联《税务日历配置》 |
| 5 | 阈值类型 | `thresholdType` | 是 | STRING | 否 | — |
| 6 | 最小值 | `minimumValue` | 是 | NUMBER | 否 | — |
| 7 | 最大值 | `maximumValue` | 否 | NUMBER | 否 | — |
| 8 | 阈值应税基准 | `thresholdTaxableBasisType` | 否 | STRING | 否 | — |
| 9 | 生效日期 | `effectiveDate` | 是 | DATE yyyy-MM-dd | 否 | — |
| 10 | 失效日期 | `disableDate` | 否 | DATE yyyy-MM-dd | 否 | — |

#### 税码扩展信息（TAX_ATTRIBUTE_INFO）

> 该页签仅英文包提供，中文字段名为依据字段语义的翻译。

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 税码编码 | `taxRateCode` | 是 | STRING | 否 | 关联编码；目标未在资料中明确 |
| 2 | 税种编码 | `taxCategoryCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_050；关联《税种配置》 |
| 3 | 税务扩展类型编码 | `taxAttributeTypeCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_210；关联《税务扩展类型配置》 |
| 4 | 税务扩展编码 | `taxAttributeCode` | 是 | STRING | 否 | 关联编码；目标未在资料中明确 |
| 5 | 税务扩展描述 | `taxAttributeDescription` | 否 | STRING | 否 | 描述说明 |
| 6 | 生效日期 | `effectiveDate` | 是 | DATE yyyy-MM-dd | 否 | — |
| 7 | 失效日期 | `disableDate` | 否 | DATE yyyy-MM-dd | 否 | — |

#### 税组分配信息（TAX_GROUP_ASSIGNMENT_INFO）

> 该页签仅英文包提供，中文字段名为依据字段语义的翻译。

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 税组编码 | `taxGroupCode` | 是 | STRING | 否 | 关联编码；目标未在资料中明确 |
| 2 | 税组的税种编码 | `taxGroupsTaxCategoryCode` | 是 | STRING | 否 | 关联编码；目标未在资料中明确 |
| 3 | 税码编码 | `taxRateCode` | 是 | STRING | 否 | 关联编码；目标未在资料中明确 |
| 4 | 税码的税种编码 | `taxCodesTaxCategoryCode` | 是 | STRING | 否 | 关联编码；目标未在资料中明确 |
| 5 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |

#### 税科目信息（TAX_ACCOUNTS_INFO）

> 该页签仅英文包提供，中文字段名为依据字段语义的翻译。

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 税码编码 | `taxRateCode` | 是 | STRING | 否 | 关联编码；目标未在资料中明确 |
| 2 | 税种编码 | `taxCategoryCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_050；关联《税种配置》 |
| 3 | 管理单元编码 | `unitCode` | 是 | STRING | 否 | 税科目所属管理单元 |
| 4 | 税务应收/应付 | `taxRecoverableLiability` | 是 | STRING | 否 | — |
| 5 | 期间税 | `interimTax` | 否 | ENUM | 否 | `Y` / `N` |
| 6 | 删除标识 | `deleteFlag` | 是 | ENUM | 否 | `Y` / `N` |

### 10. MERP_HTAX_SS_100 — 税决定码配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_100 | 税决定码配置 | 税决定码作为计税要素的其中一种特殊的要素，基于单个税码或多个税码维护税决定码 | 100 | TAX_UNIT | MERP_HTAX_SS_030 | 税决定码,决定码,determination code,税码组合 | 用户提供 |

#### 税决定码（TAX DETERMINATION CODE）

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 税决定码编码 | `taxDeterminationCode` | 是 | STRING | 是 | 业务唯一主键，新建不能重复 |
| 2 | 税决定码名称 | `taxDeterminationCodeName` | 是 | STRING | 否 | 名称 |
| 3 | 税务体系类型 | `taxSystemType` | 是 | STRING | 否 | — |
| 4 | 税决定码描述 | `taxDeterminationCodeDescription` | 否 | STRING | 否 | 描述说明 |
| 5 | 国家地区编码 | `territory` | 否 | STRING | 否 | 基础数据「国家地区」（系统管理-基础数据管理-国家地区） |
| 6 | 进销项 | `inputOrOutput` | 否 | ENUM | 否 | 进项 / 销项（`Input` / `Output`） |
| 7 | 计税时点 | `taxPointBasis` | 是 | ENUM | 否 | 发票 / 支付（`Invoice` / `Payment`） |
| 8 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |
| 9 | 计税单元编码 | `taxUnitCode` | 否 | STRING | 否 | 税决定码可分配至一个或多个计税单元 |
| 10 | 有效日期 | `effectiveDate` | 否 | DATE yyyy-MM-dd | 否 | — |
| 11 | 失效日期 | `disableDate` | 否 | DATE yyyy-MM-dd | 否 | — |

### 11. MERP_HTAX_SS_110 — 计税公式配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_110 | 计税公式配置 | 计税公式用于设定税额计算过程中的方法或公式 | 110 | TAX_UNIT | MERP_HTAX_SS_030 | 计税公式,计算公式,formula,税额计算,计算方法 | **推导结构，待确认** |

#### 计税公式（TAX_FORMULA）— 推导结构，待确认

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 计税公式编码 | `taxFormulaCode` | 是 | STRING | 是 | 推导的计税公式唯一编码 |
| 2 | 计税公式名称 | `taxFormulaName` | 是 | STRING | 否 | 名称 |
| 3 | 计税单元编码 | `taxUnitCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_030；依据目录依赖推导 |
| 4 | 公式表达式 | `formulaExpression` | 是 | STRING | 否 | 税额计算的方法或公式；表达式语法待确认 |
| 5 | 计税公式描述 | `taxFormulaDescription` | 否 | STRING | 否 | 描述说明 |
| 6 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |

### 12. MERP_HTAX_SS_115 — 值集配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_115 | 值集配置 | 自定义值集，用于映射集配置时可通过选定值集限制映射来源或目标值的范围 | 115 | GLOBAL | — | 值集,自定义值集,value set,映射范围 | **推导结构，待确认** |

#### 值集定义（VALUE_SET_DEFINITION）— 推导结构，待确认

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 值集编码 | `valueSetCode` | 是 | STRING | 是 | 推导的值集唯一编码 |
| 2 | 值集名称 | `valueSetName` | 是 | STRING | 否 | 名称 |
| 3 | 值集描述 | `valueSetDescription` | 否 | STRING | 否 | 描述说明 |
| 4 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |

#### 值集值（VALUE_SET_VALUE）— 推导结构，待确认

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 值集编码 | `valueSetCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_115；所属值集 |
| 2 | 值编码 | `valueCode` | 是 | STRING | 是 | 同一值集内唯一 |
| 3 | 值名称 | `valueName` | 是 | STRING | 否 | 名称 |
| 4 | 值描述 | `valueDescription` | 否 | STRING | 否 | 描述说明 |
| 5 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |

### 13. MERP_HTAX_SS_120 — 映射集配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_120 | 映射集配置 | 映射集可用于设定计税要素转换规则 | 120 | GLOBAL | MERP_HTAX_SS_020 | 映射集,mapping set,映射,要素转换,值映射 | 用户提供 |

#### 计税要素映射集（Tax Factors Mapping Set）

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 计税要素映射集编码 | `mappingSetCode` | 是 | STRING | 是 | 映射集唯一编码 |
| 2 | 计税要素映射集名称 | `mappingSetName` | 是 | STRING | 否 | 名称 |
| 3 | 自动生成映射信息编码标识 | `taxDfMappingCodeAutoFlag` | 是 | ENUM | 否 | `Y` / `N` |
| 4 | 前缀类型 | `taxDfMappingCodePrefixType` | 否 | ENUM | 否 | 自定义 / 字段属性（`USER_DEFINITION` / `PROPERTIES`） |
| 5 | 前缀 | `taxDfMappingCodePrefix` | 否 | STRING | 否 | — |
| 6 | 序列长度 | `taxDfMappingCodeSuffixLen` | 否 | NUMBER | 否 | 自动生成编码的序列长度 |
| 7 | 映射集有效标识 | `mappingSetEnableFlag` | 是 | ENUM | 否 | `Y` / `N` |
| 8 | 计税要素映射集描述 | `mappingSetDescription` | 否 | STRING | 否 | 描述说明 |
| 9 | 要素来源类型 | `elementSourceType` | 是 | ENUM | 否 | 来源要素 / 目标计税要素（`SOURCE_ELEMENT` / `TAX_DETERMINATION_FACTOR`） |
| 10 | 要素字段 | `elementValueListName` | 是 | STRING | 否 | 来源要素对应的字段（中英文模板对该列命名略有差异：Element Value List Name） |
| 11 | 要素序号 | `elementSequenceNumber` | 是 | NUMBER | 否 | 要素在映射集中的顺序 |
| 12 | 要素编码 | `elementCode` | 是 | STRING | 否 | 关联编码；目标未在资料中明确 |
| 13 | 要素名称 | `elementName` | 是 | STRING | 否 | 名称 |
| 14 | 要素别名 | `elementNameAlias` | 否 | STRING | 否 | — |
| 15 | 值集类型 | `valueListType` | 是 | ENUM | 否 | 计税要素 / 快码 / 文本类型 / 值集配置（`TAX_DETERMINATION_FACTOR` / `LOOKUP_TYPE` / `TEXT` / `VALUE_SET`） |
| 16 | 值列表 | `valueList` | 是 | STRING | 否 | 值集类型=值集配置时填写《值集配置》中的值集编码；REFERENCE → MERP_HTAX_SS_115 |
| 17 | 要素有效标识 | `elementEnableFlag` | 是 | ENUM | 否 | `Y` / `N` |
| 18 | 字段必填 | `nullFlag` | 是 | ENUM | 否 | `Y` / `N` |
| 19 | 业务主键 | `keyFlag` | 是 | ENUM | 否 | `Y` / `N`；此字段自身是“是否业务主键”的标志，不据此把该字段标为主键 |
| 20 | 查询条件 | `searchableFlag` | 是 | ENUM | 否 | `Y` / `N` |

### 14. MERP_HTAX_SS_130 — 税则推导条件配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_130 | 税则推导条件配置 | 推导条件是税则配置的前提，可以设定各类计税要素的匹配条件 | 130 | GLOBAL | MERP_HTAX_SS_020 | 推导条件,税则条件,condition,匹配条件,计税要素条件 | 用户提供 |

#### 计税推导条件（TAX_RULE_CONDITION）

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 计税推导条件编码 | `taxRuleConditionCode` | 是 | STRING | 是 | 业务唯一主键，新建不能重复 |
| 2 | 计税推导条件名称 | `taxRuleConditionName` | 是 | STRING | 否 | 名称 |
| 3 | 国家地区编码 | `territoryCode` | 否 | STRING | 否 | 基础数据「国家地区」（系统管理-基础数据管理-国家地区） |
| 4 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |
| 5 | 计税推导条件描述 | `taxRuleConditionDescription` | 否 | STRING | 否 | 描述说明 |
| 6 | 且/或 | `andOr` | 否 | ENUM | 否 | 且 / 或（`AND` / `OR`） |
| 7 | ( | `leftParenthesis` | 否 | STRING | 否 | 左括号，用于条件分组；原 Field 为“(”，fieldCode 按说明补齐语义 |
| 8 | 计税要素类型 | `taxRuleFactorType` | 是 | STRING | 否 | 快码取值；为“交易方”“行政区划”“税区”时须填写限定词 |
| 9 | 限定词 | `classQualifier` | 否（条件必填） | STRING | 否 | 当计税要素类型为交易方/行政区划/税区时必填，限定类型范围 |
| 10 | 计税要素编码 | `taxDeterminationFactorCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_020；关联《计税要素配置》 |
| 11 | 条件 | `operator` | 是 | ENUM | 否 | 等于 / 大于 / 大于等于 / 不为空 / 为空（`Equal To` / `Greater Than` / `Greater Than Or Equal To` / `Is Not Null` / `Is Null`） |
| 12 | 计税要素值 | `taxDeterminationFactorValue` | 是 | STRING | 否 | 条件比较值，下拉取值依计税要素类型而定 |
| 13 | ) | `rightParenthesis` | 否 | STRING | 否 | 右括号，用于条件分组；原 Field 为“)”，fieldCode 按说明补齐语义 |

### 15. MERP_HTAX_SS_140 — 税则配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_140 | 税则配置 | 税则是指依照标准计税引擎的计税规则，推导税码或计算税金的通用规则 | 140 | TAX_UNIT | MERP_HTAX_SS_130 | 税则,tax rule,推导规则,税码推导,税金计算 | 用户提供 |

#### 计税推导规则（TAX_RULE）

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 税务体系类型 | `taxSystemType` | 是 | STRING | 否 | — |
| 2 | 计税单元编码 | `taxUnitCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_030；关联《计税单元配置》 |
| 3 | 税制编码 | `taxRegimeCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_040；关联《税制配置》 |
| 4 | 税种编码 | `taxCategoryCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_050；关联《税种配置》 |
| 5 | 税则类型 | `ruleType` | 是 | ENUM | 否 | 税率税则 / 管辖地税则 / 税适用性税则 / 税基税则 / 税金税则（`Determine Tax Rate` / `Determine Place of Supply` / `Determine Tax Applicability` / `Determine Taxable Basis` / `Determine Tax Amount`） |
| 6 | 税则编码 | `taxRuleCode` | 是 | STRING | 否 | 同一税种、同一税则类型下可建多个税则，相同税则编码优先级不能重复 |
| 7 | 税则名称 | `taxRuleName` | 是 | STRING | 否 | 名称 |
| 8 | 税则优先级 | `rulePrecedenceLevel` | 是 | NUMBER | 否 | 正整数，越小优先级越高 |
| 9 | 进销项 | `inputOrOutput` | 否 | STRING | 否 | 原资料类型为文本 |
| 10 | 税务交易事件类型 | `taxTransactionType` | 否 | STRING | 否 | REFERENCE → MERP_HTAX_SS_010；关联《计税交易事件类型配置》 |
| 11 | 税务属性编码 | `taxNature` | 否 | STRING | 否 | REFERENCE → MERP_HTAX_SS_060；关联《税务属性配置》 |
| 12 | 税则描述 | `taxRuleDescription` | 否 | STRING | 否 | 描述说明 |
| 13 | 有效标识 | `taxRuleEnableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |
| 14 | 税则生效时间 | `taxRuleEffectiveDate` | 是 | DATE yyyy-MM-dd | 否 | — |
| 15 | 税则失效时间 | `taxRuleDisableDate` | 否 | DATE yyyy-MM-dd | 否 | — |
| 16 | 税则结果推导条件编码 | `taxRuleConditionCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_130；关联《税则推导条件配置》 |
| 17 | 税则结果优先级 | `resultPrecedenceLevel` | 是 | NUMBER | 否 | 正整数，越小优先级越高；同一税则编码下不能重复 |
| 18 | 税则推导结果 | `taxRuleResult` | 是 | STRING | 否 | 税则命中后的推导结果（如税码编码） |
| 19 | 税则结果推导描述 | `taxRuleResultDescription` | 否 | STRING | 否 | 描述说明 |
| 20 | 税则结果有效标识 | `resultEnableFlag` | 是 | ENUM | 否 | `Y` / `N` |
| 21 | 税则结果生效时间 | `resultEffectiveDate` | 是 | DATE yyyy-MM-dd | 否 | — |
| 22 | 税则结果失效时间 | `resultDisableDate` | 否 | DATE yyyy-MM-dd | 否 | — |

#### 税则默认配置（DEFAULT_PROFILE）

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 税务体系类型 | `taxSystemType` | 是 | STRING | 否 | — |
| 2 | 计税单元编码 | `taxUnitCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_030；关联《计税单元配置》 |
| 3 | 税制编码 | `taxRegimeCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_040；关联《税制配置》 |
| 4 | 税种编码 | `taxCategoryCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_050；关联《税种配置》 |
| 5 | 税则类型 | `ruleType` | 是 | ENUM | 否 | 管辖地税则 / 税适用性税则 / 税基税则 / 税金税则（`Determine Place of Supply` / `Determine Tax Applicability` / `Determine Taxable Basis` / `Determine Tax Amount`） |
| 6 | 税则默认配置 | `default` | 否 | STRING | 否 | 该税则类型的默认取值，下拉取值依税则类型而定（如注册收票方 / 适用 / STANDARD_TAXABLE_BASIS / STANDARD_TAX_CALCULATION） |

#### 税则扩展信息（TAX_ATTRIBUTE_INFO）

> 该页签仅英文模板提供；页签内各列的英文模板边界逐行保留。

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 税则编码 | `taxRuleCode` | 是 | STRING | 否 | 关联编码；目标未在资料中明确；仅英文模板提供该列 |
| 2 | 税务扩展类型编码 | `taxAttributeTypeCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_210；关联《税务扩展类型配置》；该页签仅英文模板提供；仅英文模板提供该列 |
| 3 | 税务扩展编码 | `taxAttributeCode` | 是 | STRING | 否 | 关联编码；目标未在资料中明确；仅英文模板提供该列 |
| 4 | 税务扩展描述 | `taxAttributeDescription` | 否 | STRING | 否 | 描述说明；仅英文模板提供该列 |
| 5 | 生效日期 | `effectiveDate` | 是 | DATE yyyy-MM-dd | 否 | 仅英文模板提供该列 |
| 6 | 失效日期 | `disableDate` | 否 | DATE yyyy-MM-dd | 否 | 仅英文模板提供该列 |

### 16. MERP_HTAX_SS_150 — 例外税率配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_150 | 例外税率配置 | 例外税率通常指在特定条件下适用的特殊税率 | 150 | TAX_UNIT | MERP_HTAX_SS_090 | 例外税率,特殊税率,exception rate,特殊场景税率 | **推导结构，待确认** |

#### 例外税率（TAX_EXCEPTION_RATE）— 推导结构，待确认

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 例外税率编码 | `exceptionRateCode` | 是 | STRING | 是 | 推导的例外税率唯一编码 |
| 2 | 例外税率名称 | `exceptionRateName` | 是 | STRING | 否 | 名称 |
| 3 | 税码编码 | `taxRateCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_090；依据目录依赖推导 |
| 4 | 适用条件说明 | `applicableConditionDescription` | 否 | STRING | 否 | 特定适用条件的文字说明；结构化条件模型待确认 |
| 5 | 例外税率 | `exceptionRate` | 是 | NUMBER | 否 | 特殊税率数值 |
| 6 | 生效日期 | `effectiveDate` | 是 | DATE yyyy-MM-dd | 否 | — |
| 7 | 失效日期 | `disableDate` | 否 | DATE yyyy-MM-dd | 否 | — |
| 8 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |

### 17. MERP_HTAX_SS_180 — 税区类型配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_180 | 税区类型配置 | 税制所属的区域类型，类型包括国家地区、税务区域 | 160 | GLOBAL | — | 税区类型,行政区划,税区,区域类型 | 用户提供 |

#### 税区类型（Tax Zone Type）

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 税区类型 | `taxZoneType` | 是 | STRING | 是 | 税区类型唯一编码 |
| 2 | 税区类型名称 | `taxZoneTypeName` | 是 | STRING | 否 | 名称 |
| 3 | 行政区划层级 | `adminDivisionLevel` | 是 | ENUM | 否 | 国家地区 / 州\|省 / 城市 / 乡镇 / 街道（`Territory` / `State\|Province` / `City` / `County` / `Street`） |
| 4 | 行政区划编码 | `adminDivisionCode` | 否 | STRING | 否 | 该层级对应的行政区划编码 |

### 18. MERP_HTAX_SS_190 — 税区配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_190 | 税区配置 | 在税区类型下配置具体的行政区划地址 | 170 | GLOBAL | MERP_HTAX_SS_180 | 税区,tax zone,区域,行政区划地址 | 用户提供 |

#### 税区（Tax Zone）

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 税区类型 | `taxZoneType` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_180；关联《税区类型配置》 |
| 2 | 税区编码 | `taxZoneCode` | 是 | STRING | 是 | REFERENCE → MERP_HTAX_SS_190；原资料写“关联《税区配置》”；税区记录编码 |
| 3 | 税区名称 | `taxZoneName` | 是 | STRING | 否 | 名称 |
| 4 | 税区别名 | `taxZoneNameAlias` | 否 | STRING | 否 | — |
| 5 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |
| 6 | 地址明细 | `addressDetail` | 是 | STRING | 否 | 按行政层级拼接的编码串，如 CN:CN-13:CN-13-001:CN-13-001-04（各级编码以冒号分隔） |
| 7 | 地址明细生效日期 | `effectiveDate` | 是 | DATE yyyy-MM-dd | 否 | — |
| 8 | 地址明细失效日期 | `disableDate` | 否 | DATE yyyy-MM-dd | 否 | — |

### 19. MERP_HTAX_SS_200 — 涉税要素结构配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_200 | 涉税要素结构配置 | 用户自定义涉税要素是指可以为不同计税单元自定义统一的进项或销项涉税要素结构 | 180 | TAX_UNIT | MERP_HTAX_SS_030 | 涉税要素,进项,销项,进项要素,销项要素 | **推导结构，待确认** |

#### 涉税要素结构定义（TAX_ELEMENT_STRUCTURE）— 推导结构，待确认

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 涉税要素结构编码 | `taxElementStructureCode` | 是 | STRING | 是 | 推导的涉税要素结构唯一编码 |
| 2 | 涉税要素结构名称 | `taxElementStructureName` | 是 | STRING | 否 | 名称 |
| 3 | 计税单元编码 | `taxUnitCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_030；依据目录依赖推导 |
| 4 | 进销项 | `inputOrOutput` | 是 | ENUM | 否 | 进项 / 销项（`Input` / `Output`） |
| 5 | 结构描述 | `structureDescription` | 否 | STRING | 否 | 描述说明 |
| 6 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |

#### 涉税要素结构明细（TAX_ELEMENT_STRUCTURE_DETAIL）— 推导结构，待确认

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 涉税要素结构编码 | `taxElementStructureCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_200；所属结构 |
| 2 | 要素编码 | `elementCode` | 是 | STRING | 是 | 同一涉税要素结构内唯一 |
| 3 | 要素名称 | `elementName` | 是 | STRING | 否 | 名称 |
| 4 | 数据类型 | `dataType` | 是 | STRING | 否 | 要素值的数据类型；可用类型范围待确认 |
| 5 | 必填标识 | `mandatoryFlag` | 是 | ENUM | 否 | `Y` / `N`；该要素在结构中是否必填 |
| 6 | 要素描述 | `elementDescription` | 否 | STRING | 否 | 描述说明 |
| 7 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |

### 20. MERP_HTAX_SS_210 — 税务扩展类型配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_210 | 税务扩展类型配置 | 用于设定纳税人向税务机关提交的、用于计算和缴纳应纳税款相关资料需要使用的信息 | 190 | TAX_UNIT | MERP_HTAX_SS_050 | 税务扩展,纳税申报,attribute,申报信息,税务信息 | 用户提供 |

#### 纳税申报类型信息（TAX_ATTRIBUTE_TYPE_INFO）

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 纳税申报类型编码 | `taxAttributeTypeCode` | 是 | STRING | 是 | 不能与已有编码重复 |
| 2 | 纳税申报类型名称 | `taxAttributeTypeName` | 是 | STRING | 否 | 名称 |
| 3 | 税制编码 | `taxRegimeCode` | 否 | STRING | 否 | REFERENCE → MERP_HTAX_SS_040；关联《税制配置》 |
| 4 | 税种编码 | `taxCategoryCode` | 否 | STRING | 否 | REFERENCE → MERP_HTAX_SS_050；关联《税种配置》 |
| 5 | 纳税申报类型定义编码 | `taxAttributeTypeSetCode` | 否 | STRING | 否 | 取自快码 TAX_ATTRIBUTE_TYPE_SET，模板限定为「纳税申报（TAX REPORTING）」 |
| 6 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |

#### 纳税申报信息（TAX_ATTRIBUTE_INFO）

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 纳税申报类型编码 | `taxAttributeTypeCode` | 是 | STRING | 否 | 关联编码；目标未在资料中明确 |
| 2 | 纳税申报编码 | `taxAttributeCode` | 是 | STRING | 是 | 同一纳税申报类型下不允许重复 |
| 3 | 纳税申报描述 | `taxAttributeDescription` | 是 | STRING | 否 | 描述说明 |
| 4 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |

### 21. MERP_HTAX_SS_220 — 税务地址别名配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_220 | 税务地址别名配置 | 地址别名是指对某个地址的约定俗成的替代名称或简化称呼 | 200 | GLOBAL | — | 地址别名,税务地址,address alias,地址简称 | **推导结构，待确认** |

#### 税务地址别名（GEOGRAPHY_ALIAS）— 推导结构，待确认

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 地址别名编码 | `addressAliasCode` | 是 | STRING | 是 | 推导的地址别名唯一编码 |
| 2 | 地址别名名称 | `addressAliasName` | 是 | STRING | 否 | 地址的替代名称或简化称呼 |
| 3 | 原地址 | `originalAddress` | 是 | STRING | 否 | 别名所对应的原地址；地址标识或文本形式待确认 |
| 4 | 地址别名描述 | `addressAliasDescription` | 否 | STRING | 否 | 描述说明 |
| 5 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |

### 22. MERP_HTAX_SS_230 — 税务日历配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_230 | 税务日历配置 | 记录与税务申报相关的重要日期期间，用于累进税率 | 210 | GLOBAL | — | 税务日历,申报周期,calendar,申报日期,期间 | **推导结构，待确认** |

#### 税务日历定义（TAX_CALENDAR_DEFINITION）— 推导结构，待确认

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 税务日历编码 | `taxCalendarCode` | 是 | STRING | 是 | 推导的税务日历唯一编码 |
| 2 | 税务日历名称 | `taxCalendarName` | 是 | STRING | 否 | 名称 |
| 3 | 税务日历描述 | `taxCalendarDescription` | 否 | STRING | 否 | 描述说明 |
| 4 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |

#### 税务日历期间（TAX_CALENDAR_PERIOD）— 推导结构，待确认

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 税务日历编码 | `taxCalendarCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_230；所属税务日历 |
| 2 | 期间编码 | `periodCode` | 是 | STRING | 是 | 同一税务日历内唯一 |
| 3 | 期间名称 | `periodName` | 是 | STRING | 否 | 名称 |
| 4 | 期间开始日期 | `periodStartDate` | 是 | DATE yyyy-MM-dd | 否 | 税务申报或累进税率期间开始日期 |
| 5 | 期间结束日期 | `periodEndDate` | 是 | DATE yyyy-MM-dd | 否 | 税务申报或累进税率期间结束日期 |
| 6 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |

### 23. MERP_HTAX_SS_240 — 通用要素原子服务配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_240 | 通用要素原子服务配置 | 对于无法通过映射集转换的场景，可以通过通用要素转换服务进行更灵活的转换 | 220 | GLOBAL | — | 原子服务,通用要素服务,atomic service,灵活转换 | **推导结构，待确认** |

#### 通用要素原子服务（GENERIC_ELEMENT_ATOMIC_SERVICE）— 推导结构，待确认

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 原子服务编码 | `atomicServiceCode` | 是 | STRING | 是 | 推导的原子服务唯一编码 |
| 2 | 原子服务名称 | `atomicServiceName` | 是 | STRING | 否 | 名称 |
| 3 | 服务地址或实现标识 | `serviceAddress` | 是 | STRING | 否 | 用于定位通用要素转换服务；具体形式待确认 |
| 4 | 原子服务描述 | `atomicServiceDescription` | 否 | STRING | 否 | 描述说明 |
| 5 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |

### 24. MERP_HTAX_SS_250 — 通用要素转换服务出入口配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_250 | 通用要素转换服务出入口配置 | 用于设定一种类型的通用要素转换服务参数，可灵活定义服务出入口 | 230 | GLOBAL | — | 转换服务,服务出入口,service entry,服务参数 | **推导结构，待确认** |

#### 转换服务出入口（CONVERSION_SERVICE_ENTRY）— 推导结构，待确认

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 服务出入口编码 | `serviceEntryCode` | 是 | STRING | 是 | 推导的服务出入口参数记录唯一编码 |
| 2 | 服务出入口名称 | `serviceEntryName` | 是 | STRING | 否 | 名称 |
| 3 | 原子服务编码 | `atomicServiceCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_240；依据“通用要素转换服务”语义推导 |
| 4 | 出入方向 | `entryDirection` | 是 | ENUM | 否 | 入口 / 出口（`INPUT` / `OUTPUT`） |
| 5 | 参数编码 | `parameterCode` | 是 | STRING | 否 | 服务参数编码 |
| 6 | 参数名称 | `parameterName` | 是 | STRING | 否 | 名称 |
| 7 | 数据类型 | `dataType` | 是 | STRING | 否 | 参数值的数据类型；可用类型范围待确认 |
| 8 | 必填标识 | `mandatoryFlag` | 是 | ENUM | 否 | `Y` / `N`；调用服务时该参数是否必填 |
| 9 | 参数描述 | `parameterDescription` | 否 | STRING | 否 | 描述说明 |
| 10 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |

### 25. MERP_HTAX_SS_260 — 通用要素转换服务规则配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_260 | 通用要素转换服务规则配置 | 通用要素转换服务中可配置一个或多个转换规则 | 240 | GLOBAL | — | 转换规则,服务规则,conversion rule,服务转换 | **推导结构，待确认** |

#### 通用要素转换服务规则（CONVERSION_SERVICE_RULE）— 推导结构，待确认

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 转换服务规则编码 | `conversionServiceRuleCode` | 是 | STRING | 是 | 推导的转换服务规则唯一编码 |
| 2 | 转换服务规则名称 | `conversionServiceRuleName` | 是 | STRING | 否 | 名称 |
| 3 | 原子服务编码 | `atomicServiceCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_240；依据“通用要素转换服务中”语义推导 |
| 4 | 转换规则表达式 | `conversionRuleExpression` | 是 | STRING | 否 | 要素转换规则内容；表达式语法待确认 |
| 5 | 转换服务规则描述 | `conversionServiceRuleDescription` | 否 | STRING | 否 | 描述说明 |
| 6 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |

### 26. MERP_HTAX_SS_160 — 计税要素转换规则配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_160 | 计税要素转换规则配置 | 计税要素转换规则通常指在税务计算中，将不同形式的计税要素进行转换或调整 | 250 | GLOBAL | MERP_HTAX_SS_260 | 转换规则,要素转换,转换调整 | **推导结构，待确认** |

#### 计税要素转换规则（TRANSFORMATION_RULE）— 推导结构，待确认

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 转换规则编码 | `transformRuleCode` | 是 | STRING | 是 | 推导的计税要素转换规则唯一编码 |
| 2 | 转换规则名称 | `transformRuleName` | 是 | STRING | 否 | 名称 |
| 3 | 转换服务规则编码 | `conversionServiceRuleCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_260；依据目录依赖推导 |
| 4 | 来源计税要素编码 | `sourceTaxDeterminationFactorCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_020；待转换的来源计税要素 |
| 5 | 目标计税要素编码 | `targetTaxDeterminationFactorCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_020；转换后的目标计税要素 |
| 6 | 转换规则描述 | `transformRuleDescription` | 否 | STRING | 否 | 描述说明 |
| 7 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |

### 27. MERP_HTAX_SS_170 — 计税要素转换场景配置

| configItemCode | configItemName | configItemDescription | configItemOrder | configItemLevel | configItemDeps | configKeyword | 结构来源 |
| --- | --- | --- | ---: | --- | --- | --- | --- |
| MERP_HTAX_SS_170 | 计税要素转换场景配置 | 一类特殊计税要素转换规则的集合 | 260 | TAX_UNIT | MERP_HTAX_SS_160 | 转换场景,要素转换场景,场景配置 | 用户提供 |

#### 转换场景定义（TRANSFORMATION_SCENARIO）

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 转换场景编码 | `transformScenarioCode` | 是 | STRING | 是 | 转换场景记录编码；原资料说明为“关联编码”，未明确目标配置项 |
| 2 | 转换场景名称 | `transformScenarioName` | 是 | STRING | 否 | 名称 |
| 3 | 进销项 | `inputOrOutput` | 是 | ENUM | 否 | 进项 / 销项（`Input` / `Output`） |
| 4 | 来源 | `source` | 否 | ENUM | 否 | 采购履行 / 应付 / 订单 / 应收（`HPO` / `HAP` / `HSO` / `HAR`） |
| 5 | 有效标识 | `enableFlag` | 是 | ENUM | 否 | `Y` / `N`；是否有效 |
| 6 | 计税模式编码 | `taxCalculationModeCode` | 是 | ENUM | 否 | 税则推导计税 / 税行推导计税 / 付款时点代扣税行推导计税（`Tax Rule Derivation` / `Tax Line Derivation` / `Payment WHT Derivation`）；关联编码，目标未在资料中明确 |
| 7 | 转换场景描述 | `transformScenarioDescription` | 否 | STRING | 否 | 描述说明 |
| 8 | 准入条件 | `entryCriteria` | 否 | STRING | 否 | — |

#### 规则清单（RULE_LIST）

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 转换场景编码 | `transformScenarioCode` | 是 | STRING | 否 | 关联编码；目标未在资料中明确 |
| 2 | 转换规则顺序号 | `sequence` | 是 | NUMBER | 否 | 场景内规则执行顺序 |
| 3 | 转换规则编码 | `transformRuleCode` | 是 | STRING | 否 | REFERENCE → MERP_HTAX_SS_160；关联《计税要素转换规则配置》 |

#### 转换场景分配信息（SCENARIO_ASSIGNMENT）

| 序号 | 中文字段名 | fieldCode | 必填 | 类型 | 主键 | 引用/枚举/说明 |
| ---: | --- | --- | --- | --- | --- | --- |
| 1 | 转换场景编码 | `transformScenarioCode` | 是 | STRING | 否 | 关联编码；目标未在资料中明确 |
| 2 | 分配计税单元编码 | `taxUnit` | 是 | STRING | 否 | 场景分配到的计税单元 |
| 3 | 生效日期 | `effectiveDate` | 是 | DATE yyyy-MM-dd | 否 | — |
| 4 | 失效日期 | `disableDate` | 否 | DATE yyyy-MM-dd | 否 | — |

## 待确认事项

1. **11 项推导结构需确认**：`MERP_HTAX_SS_010`、`MERP_HTAX_SS_110`、`MERP_HTAX_SS_115`、`MERP_HTAX_SS_150`、`MERP_HTAX_SS_200`、`MERP_HTAX_SS_220`、`MERP_HTAX_SS_230`、`MERP_HTAX_SS_240`、`MERP_HTAX_SS_250`、`MERP_HTAX_SS_260`、`MERP_HTAX_SS_160` 均无用户提供的导入模板。本文结构仅依据目录描述和依赖推导，字段、必填性、主键作用域、枚举、引用以及是否需要子表均待业务确认。
2. **多 section 当前实现不能直接压平**：多个配置项包含两个或更多页签/子表，各 section 具有不同记录粒度和字段集合，当前实现不能将其直接压平为单一平表。
3. **`configItemDeps` 语义后续确认**：依赖配置项编码的展示方式、校验规则，以及它对排序和执行顺序的具体语义，均需后续确认；本文不预设其运行时行为。
