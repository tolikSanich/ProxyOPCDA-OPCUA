package com.opcproxy.scada.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Правило индикации. Привязка: tagId ИЛИ hierarchyNodeId (любой тег поддерева)
 * ИЛИ categoryCode при CATEGORY_ACTIVE.
 *
 * <p>priority: меньше = важнее. FILL и BORDER резолвятся НЕЗАВИСИМО, поэтому
 * «зелёная заливка + синяя мигающая рамка» выполнимы одновременно.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record ShapeBindingRuleDto(
        int priority,
        Long tagId,
        Long hierarchyNodeId,
        String categoryCode,
        RuleConditionType condition,
        String compareValue,
        TargetPart target,
        String color,
        boolean blink,
        String blinkAltColor,
        SoundType sound
) {
    public ShapeBindingRuleDto {
        if (priority < 1) priority = 100;
        if (target == null) target = TargetPart.FILL;
        if (sound == null) sound = SoundType.NONE;
        if (color == null || color.isBlank()) color = "#E53935";
    }

    /** Правило красит заливку. */
    public boolean paintsFill() {
        return target == TargetPart.FILL || target == TargetPart.BOTH;
    }

    /** Правило красит рамку. */
    public boolean paintsBorder() {
        return target == TargetPart.BORDER || target == TargetPart.BOTH;
    }
}