package usdot.v2x.app.api.models.dto.provider;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Effective values of a provider topic variable and where they come from.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(description = "Effective values of a {name} topic variable")
public class TopicVariableResponse {

    /** Where the effective values come from. */
    public enum Source {
        /** Set through the admin API. */
        OVERRIDE,
        /** Environment/yml default ({@code mqtt.topic-variables}). */
        DEFAULT
    }

    @Schema(example = "subscribeAgency")
    private String name;

    @Schema(description = "Values the API substitutes, joined with '|' when there are several", example = "[\"DDOT\", \"Raven\"]")
    private List<String> values;

    @Schema(description = "OVERRIDE when set through the admin API, DEFAULT when from the environment")
    private Source source;

    @Schema(description = "Environment default, if any; applies again after the override is deleted")
    private List<String> defaultValues;
}
