/** CPU strength tier, shared by Checkers and Chess (see {@link GameAi}). */
public enum CpuDifficulty {
    EASY("Easy"),
    MEDIUM("Medium"),
    HARD("Hard");

    private final String label;

    CpuDifficulty(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    /** Parses "easy" / "medium" / "hard" (case-insensitive); null if unknown. */
    public static CpuDifficulty parse(String text) {
        if (text == null) {
            return null;
        }
        for (CpuDifficulty d : values()) {
            if (d.name().equalsIgnoreCase(text.trim())) {
                return d;
            }
        }
        return null;
    }
}
