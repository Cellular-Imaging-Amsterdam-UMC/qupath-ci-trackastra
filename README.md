# CI Trackastra for QuPath

Link already segmented cells, nuclei or spots across a 2D time series. Use **Extensions → CI Trackastra → Track detections** or add **CI Trackastra** to the measurement section in CI Workflow 0.1.34+. This extension wraps [Trackastra](https://github.com/weigertlab/trackastra) and uses the offline checkpoint verification, global normalization and singleton logic from [CITrackastra](https://github.com/Cellular-Imaging-Amsterdam-UMC/citrackastra). See [the user guide](https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/extensions.html#trackastra).

## Setup

Install the release JAR in the QuPath 0.7 extensions directory. Restart QuPath. Install CI Analysis 0.5.14 or later to inspect the workflow archives and movies. The updated Standalone Full instructions install the Python runtime and checkpoints. For an existing installation with compatible PyTorch, use Python 3.12 and pip install trackastra==0.5.6 dask[array] pillow. Point QUPATH_FULL_PYTHON at that interpreter. Run tools/install_trackastra.py from QuPath7-StandAlone-Full with a model directory as its argument and set CI_TRACKASTRA_MODELS to that directory. It must contain general_2d and ctc with download.json files. Restart and choose Validate model and Python environment. No models are downloaded during analysis.

## Inputs and outputs

Save the image data first. Use one Z plane, at least two frames and positive XY calibration in µm. For stacks, run a separate projection step. Use a single detection population per image. Connect the Objects output of a time-resolved detector. Select the corresponding intensity channel (numbering starts at 1). Use greedy linking for binary division or disable division for spots. The reconstructed mask uses the outer ROI or a single point. Smaller regions are painted last. A fully obscured detection remains isolated. The maximum is 65,535 labels per frame. Use up to 16 images per run with GIFs, or 32 without. Raw working files take approximately six bytes per pixel per time point. Allow extra space for feature extraction, movies and results.

The original detections and pixels are retained. Rerunning replaces the Tracking measurements on each detection. IDs restart per entry. Parent ID zero denotes no parent. Singletons are retained. The first observation in each track has no step, speed or direction. Direction uses positive X as zero, counterclockwise, with Y inverted for angles. Recorded X and Y coordinates are measured from the top left. Missing or nonmonotone acquisition timestamps disable physical speed. Verify the source clock before interpreting speed. Links and divisions are predictions.

The results folder contains counts.csv, tracks.csv and optionally tracks.gif and a PNG preview per entry. An analysis.zip supplies CI Analysis and Save Results. The movie is a display preview with the last ten positions. Playback time differs from elapsed acquisition time. The standalone command writes below ci-tracks in the project.

## Build and verification

Use JDK 25 and gradlew jar -PqupathAppDir=PATH_TO_QUPATH_APP. The offline test in tools/smoke.py requires a prepared model folder. See NOTICE.md and LICENSE.

CI Workflow validates tracking settings before starting the first processing step. Use Open example Groovy script and Open documentation from the extension menu. Validation of the runtime and checkpoints remains a separate command.

## Workflow review in 0.1.2

Review the Track quality table in Results. Each flag includes a track ID, one-based frame number, location and jump threshold. Short means at most three observations. Early ends exclude division parents and tracks still present in the last frame. Gaps skip at least one frame. A jump exceeds the largest of two pixels on the coarser axis, three times the median step per frame and the median plus five scaled median absolute deviations (1.4826 × MAD). The threshold uses finite steps in that movie in µm per frame. A flag can also reflect an exit or real motion. It never changes links or measurements. CI Workflow 0.1.45 shows totals in Inspect.
