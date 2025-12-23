# Rectangular Cell Segmentation - Fiji Plugin

A Fiji/ImageJ plugin for segmenting and tracking rectangular cells in AVI videos based on green fluorescent signals. **Note: This plugin doesn't work that well but should be able to track bright cells reasonably well in fluorescent videos and output results to an Excel sheet.**

## Usage

### Basic Workflow

1. **Open Video**: Launch Fiji and open your AVI video file
2. **Run Plugin**: Navigate to `Plugins > Segmentation > Rectangular Cell Segmentation`
3. **Configure**: Follow the dialog prompts for ROI selection, detection parameters, and output options
4. **Review Results**: Check the annotated video and exported CSV file

### CSV Output Format

The exported CSV contains:
- **Columns**: Frame, Cell ID, Length, Area, Mean Intensity (entire), Mean Intensity (first half), Mean Intensity (second half), Center X, Center Y, Front X, Front Y, Back X, Back Y

## Troubleshooting

- Ensure your video has green fluorescent signals
- Adjust min/max cell area if no cells are detected
- Check Fiji's log for processing details


