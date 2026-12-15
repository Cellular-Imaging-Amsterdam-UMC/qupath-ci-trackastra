---
name: qupath-ci-trackastra
description: Link existing QuPath detections across calibrated 2D time series. Use the CI Workflow tools to run and inspect tracks.
---

Use the TRACKASTRA step after segmentation. Connect OBJECTS in, OBJECTS, MEASUREMENTS and RESULTS out. Use an explicit Z projection for stacks. Time points must be preserved. Requires Trackastra 0.5.6, the matching verified local checkpoint and, for Results, CI Analysis 0.5.14 or later. Run Validate model and Python environment before long runs.

Example settings

```json
{"model":"general_2d","mode":"greedy","device":"auto","channel":1,"movie":true}
```

Channel is one-based. Models include general_2d and ctc. Use greedy_nodiv for non-dividing objects, greedy to allow binary splits. Device options are auto, cpu and cuda. Tracking uses all saved detections per entry. Save open edits first. Never remove source objects without approval. Track IDs are local to each image. Tracking measurements are replaced on rerun. Missing physical timestamps mean speed per frame only. Direction is counterclockwise from positive X, with Y inverted for angles. Unmatched detections can be singletons. Links and divisions are model predictions.

Use Results for count and track CSV tables, the optional overlay and movie. With a step ID of link, downstream Python scripts receive link_tracks and link_counts in request.sources and the GIF location in request.movies. Do not combine different images by track ID alone.
