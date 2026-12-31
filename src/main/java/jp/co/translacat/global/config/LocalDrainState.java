package jp.co.translacat.global.config;

/** 사용자 정보 없이 이 JVM에 남아 있는 상태의 종류와 유무만 제공한다. */
public interface LocalDrainState {
    /** 현재 세대를 종료하기 전에 확인해야 하는 상태를 반환한다. */
    Kind drainKind();

    /** 아직 보호할 상태가 하나라도 있으면 true를 반환한다. */
    boolean hasLocalState();

    enum Kind { AUTH, DELETION, CAMERA, TICKET, VOICE, NOTES, CHAT }
}
