package com.example.configmgr.perf.production;

import com.example.configmgr.perf.redis.Manifest;

interface ProductionScenario {

	String id();

	Manifest.Dataset generate(ProductionSupport support, Manifest.Dataset dataset) throws Exception;

	void measure(ProductionSupport support, Manifest.Dataset dataset) throws Exception;

	/**
	 * 本次执行的覆盖限制；非空时当前直驱矩阵只能如实记为 PARTIAL。
	 * 只声明直驱矩阵的当前缺口（例如 legacy 组件场景缺少 B6/B7 主链场景同选、memory_find_ids_scan
	 * 因 keyspace 过大跳过 SPI SCAN）并按本次执行结果重算；外部浏览器、专用规模设备、单 master 定向故障
	 * 与 legacy 组件级边界保留为独立属性（evidenceScope/mainChainEvidence/snapshotPollingCoverage/
	 * singleMasterCoverage），不作为永久 coverageLimit。
	 */
	default String coverageLimit(ProductionSupport support, Manifest.Dataset dataset) {
		return null;
	}

}
