package usdot.v2x.app.api.models.dto.provider;

import com.fasterxml.jackson.annotation.JsonInclude;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Describes how the mobile app expands the geohash token (default {@code @}) in
 * provider ACL topic templates.
 * <p>
 * The token occupies one topic level and expands to the geohash characters
 * separated by {@code /}. A <em>cell</em> is the area one geohash covers at a
 * given precision; at precision 7 it is about 153 m x 153 m, and its topic path
 * is, for example, {@code d/q/c/j/q/c/p}.
 * <p>
 * Publishing uses the cell containing the event location, at
 * {@code publishPrecision}. Subscribing uses the device's cell at
 * {@code subscribePrecision} plus every neighbouring cell within
 * {@code subscribeGridRadius} rings, so the app still receives messages
 * published just across a cell boundary. Radius 1 is a 3x3 grid: the device's
 * cell and its 8 neighbours. When the precision is lower than {@code levels},
 * the remaining levels are padded with {@code +}.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(description = "Geohash topic expansion rules for the '@' token in ACL topic templates")
public class GeohashTopicSpec {

    public static final String DEFAULT_SYMBOL = "@";
    public static final int DEFAULT_LEVELS = 7;
    public static final int DEFAULT_PRECISION = 7;
    public static final int DEFAULT_SUBSCRIBE_GRID_RADIUS = 1;

    @Schema(description = "Token that stands for the '/'-delimited geohash path", example = "@")
    private String symbol = DEFAULT_SYMBOL;

    @Schema(description = "Number of topic levels the geohash path occupies", example = "7")
    private Integer levels = DEFAULT_LEVELS;

    @Schema(description = "Geohash precision used when publishing", example = "7")
    private Integer publishPrecision = DEFAULT_PRECISION;

    @Schema(description = "Geohash precision used when subscribing", example = "7")
    private Integer subscribePrecision = DEFAULT_PRECISION;

    @Schema(description = "Rings of neighbouring cells to subscribe to around the current cell; 1 = 3x3 grid", example = "1")
    private Integer subscribeGridRadius = DEFAULT_SUBSCRIBE_GRID_RADIUS;

    /**
     * Number of geohash cells (the device's cell and its neighbours) the app
     * subscribes to for each subscribe topic: (2r+1)^2, so 9 for radius 1. A
     * rule's subscription count is the number of resolved subscribe topics
     * times this value, which is what {@code subscribeLimit} is checked against.
     *
     * @return the number of geohash cells a subscription covers
     */
    public int subscribeCellCount() {
        int side = 2 * subscribeGridRadius + 1;
        return side * side;
    }
}
