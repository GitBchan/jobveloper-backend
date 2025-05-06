package org.nexusscode.backend.survey.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@ToString
public class SurveyRequestDto {

    @JsonProperty("questionNo")
    private int questionNo;

    @JsonProperty("score")
    private int score;
}
