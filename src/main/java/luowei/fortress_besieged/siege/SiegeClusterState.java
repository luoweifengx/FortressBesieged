package luowei.fortress_besieged.siege;

/**
 * 围城集群阶段状态机：集结 → 进攻 → 自由 →（再）集结；无补兵。
 */
public enum SiegeClusterState {
	/** 等待；在锚点切比雪夫 ≤10 内找最近 OCCUPIED/BORDER 后进入 ASSAULT */
	ASSEMBLE,
	/** 对当前目标区块破块；该区块 3×3 拆空且 7×7 内还有敌对单位时转攻击，不再先拆其余领地 */
	ASSAULT,
	/** 7×7 自由追击；3×3 无敌对则回中心并可能回到 ASSEMBLE */
	FREE
}
