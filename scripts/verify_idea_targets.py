REQUIRED = frozenset({
    "IC-252.27397.103", "IU-252.27397.103", "IU-252.28539.187", "IU-253.33813.136",
    "IU-261.27258.209", "IU-262.13339.17", "IU-263.9005.84"
})


def validate(verdicts):
    missing = REQUIRED.difference(verdicts)
    incompatible = [build for build, verdict in verdicts.items() if not verdict.startswith("Compatible.")]
    if missing or incompatible:
        raise ValueError(f"Missing verifications {sorted(missing)}, incompatible builds {incompatible}")
