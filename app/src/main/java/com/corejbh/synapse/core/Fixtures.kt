package com.corejbh.synapse.core

/**
 * The single learned fact used by the Lab screen and the C++ gate test.
 * Mirrors `synapse::qaCase()` in app/src/main/cpp/snn_core.cpp — keep the two
 * in step, or the test and the screen stop describing the same experiment.
 */
object Fixtures {
    const val TAUGHT = "내 강아지 이름은 콩이야"

    val cues = listOf(
        "강아지 이름이 뭐야?",
        "우리 강아지 이름",
        "콩이",
        "강아지 이름 알려줘",
        "내 강아지 이름은?",
        "강아지 키우는 거 이름",
        "이름 뭐였지 강아지",
        "콩이 맞아?",
        "우리 집 강아지 이름 기억해?",
        "강아지 이름 콩이",
    )

    val unrelated = listOf(
        "오늘 날씨 어때",
        "비트코인 시세 알려줘",
        "내일 회의 몇 시야",
        "고양이 사료 추천",
        "주식 시장 전망",
        "택배 언제 와",
        "파이썬 리스트 정렬",
        "서울 지하철 막차",
        "커피 원두 추천",
        "노래 추천해줘",
    )
}
