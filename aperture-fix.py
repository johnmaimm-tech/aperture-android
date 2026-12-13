#!/usr/bin/env python3
import os, sys, shutil, subprocess, time, re
from pathlib import Path

def run_command(cmd):
    result = subprocess.run(cmd, shell=True, capture_output=True, text=True)
    return result.stdout.strip(), result.returncode

def backup_files():
    backup_dir = Path.home() / "aperture-backups" / f"fix-{int(time.time())}"
    backup_dir.mkdir(parents=True, exist_ok=True)
    files_to_backup = [
        "index.html",
        "android/app/src/main/assets/web/index.html",
        "android/app/src/main/java/com/aperture/gallery/MainActivity.java"
    ]
    print("\nCreating backups...")
    for f in files_to_backup:
        src = Path.cwd() / f
        if src.exists():
            dst = backup_dir / Path(f).name
            shutil.copy2(src, dst)
            print(f"  Backed up: {f}")
    print(f"\nBackups saved to: {backup_dir}")
    return backup_dir

def fix_svg_icons(content):
    print("\nFixing SVG icons...")
    icon_colors = {
        'i-grid': ['#4CAF50', '#81C784'],
        'i-albums': ['#2196F3', '#64B5F6'],
        'i-people': ['#FF9800', '#FFB74D'],
        'i-cloud': ['#9C27B0', '#BA68C8'],
        'i-trash': ['#F44336', '#E57373'],
        'i-folder': ['#FFC107', '#FFD54F'],
        'i-info': ['#00BCD4', '#4DD0E1'],
        'i-place': ['#4CAF50', '#81C784'],
        'i-play': ['#FF5722', '#FF8A65'],
    }
    for icon_id, (color1, color2) in icon_colors.items():
        pattern = f'<symbol id="{icon_id}" viewBox="0 0 24 24">(.*?)</symbol>'
        match = re.search(pattern, content, re.DOTALL)
        if match:
            icon_content = match.group(1)
            gradient_id = f"grad-{icon_id}"
            colored_icon = f'''<symbol id="{icon_id}" viewBox="0 0 24 24"><defs><linearGradient id="{gradient_id}" x1="0%" y1="0%" x2="100%" y2="100%"><stop offset="0%" style="stop-color:{color1}"/><stop offset="100%" style="stop-color:{color2}"/></linearGradient></defs>{icon_content.replace('fill="currentColor"', f'fill="url(#{gradient_id})"').replace('stroke="currentColor"', f'stroke="url(#{gradient_id})"')}</symbol>'''
            content = re.sub(pattern, colored_icon, content, flags=re.DOTALL)
    print("  Added colorful gradients to icons")
    return content

def fix_navigation_spacing(content):
    print("\nFixing navigation spacing...")
    nav_css = '\nnav { padding-bottom: env(safe-area-inset-bottom, 16px) !important; }\nbody { padding-bottom: calc(78px + env(safe-area-inset-bottom, 0px)) !important; }\n'
    if 'safe-area-inset-bottom' not in content:
        content = content.replace('</style>', nav_css + '</style>')
        print("  Added navigation spacing fixes")
    return content

def add_scan_button(content):
    print("\nAdding scan button to People tab...")
    scan_js = '''
<script>
function addPeopleScanButton() {
    const header = document.querySelector('#finderHost');
    if (header && S.tab === 'people' && !document.getElementById('scanBtn')) {
        const btn = document.createElement('button');
        btn.id = 'scanBtn';
        btn.className = 'chipbtn';
        btn.style.cssText = 'margin: 10px; padding: 8px 16px;';
        btn.innerHTML = 'Scan Faces';
        btn.onclick = async function() {
            if (window.ApertureMedia && window.ApertureMedia.startFaceScan) {
                this.disabled = true;
                this.textContent = 'Scanning...';
                window.ApertureMedia.startFaceScan();
                setTimeout(() => { this.disabled = false; this.textContent = 'Scan Faces'; }, 2000);
            }
        };
        header.insertBefore(btn, header.firstChild);
    }
}
setInterval(addPeopleScanButton, 1000);
</script>
'''
    if 'addPeopleScanButton' not in content:
        content = content.replace('</body>', scan_js + '</body>')
        print("  Added scan button to People tab")
    return content

def add_cloud_buttons(content):
    print("\nAdding upload/share buttons to Cloud tab...")
    cloud_js = '''
<script>
function addCloudButtons() {
    const cloudGrid = document.querySelector('#cloudGrid');
    if (cloudGrid && !document.getElementById('cloudUpload')) {
        const container = document.createElement('div');
        container.style.cssText = 'display: flex; gap: 10px; padding: 10px;';
        container.innerHTML = `
            <button id="cloudUpload" class="chipbtn" onclick="document.getElementById('cloudFileInput').click()">Upload</button>
            <button id="cloudShare" class="chipbtn" onclick="shareSelectedFiles()">Share</button>
            <input type="file" id="cloudFileInput" multiple accept="image/*,video/*" style="display:none" onchange="uploadFiles(this.files)">
        `;
        cloudGrid.parentNode.insertBefore(container, cloudGrid);
    }
}
setInterval(addCloudButtons, 1000);
</script>
'''
    if 'addCloudButtons' not in content:
        content = content.replace('</body>', cloud_js + '</body>')
        print("  Added upload/share buttons to Cloud tab")
    return content

def improve_image_handling(content):
    print("\nImproving image error handling...")
    img_js = '''
<script>
document.addEventListener('DOMContentLoaded', function() {
    document.querySelectorAll('img').forEach(img => {
        img.onerror = function() {
            if (!this.dataset.retries) {
                this.dataset.retries = '3';
                setTimeout(() => { this.src = this.src + '?retry=' + Date.now(); }, 1000);
            } else {
                this.style.opacity = '0.3';
                this.style.filter = 'grayscale(1)';
            }
        };
    });
});
</script>
'''
    if 'this.dataset.retries' not in content:
        content = content.replace('</body>', img_js + '</body>')
        print("  Added improved image error handling")
    return content

def update_assets():
    print("\nUpdating bundled assets...")
    src = Path.cwd() / "index.html"
    dst = Path.cwd() / "android/app/src/main/assets/web/index.html"
    if src.exists() and dst.parent.exists():
        shutil.copy2(src, dst)
        print("  Updated assets/web/index.html")

def commit_changes():
    print("\nCommitting changes...")
    output, code = run_command("git add -A")
    if code == 0:
        output, code = run_command('git commit -m "Comprehensive UI fixes: icons, navigation, buttons, error handling"')
        if code == 0:
            print("  Changes committed successfully")
            return True
    return False

def main():
    print("=" * 60)
    print("APERTURE COMPREHENSIVE AUTOMATED FIX")
    print("=" * 60)
    cwd = Path.cwd()
    if cwd.name != "aperture-hosted":
        print(f"\nERROR: Must run from ~/aperture-hosted (current: {cwd.name})")
        sys.exit(1)
    print(f"\nWorking directory: {cwd}")
    backup_dir = backup_files()
    index_path = cwd / "index.html"
    if not index_path.exists():
        print("\nERROR: index.html not found")
        sys.exit(1)
    content = index_path.read_text()
    content = fix_svg_icons(content)
    content = fix_navigation_spacing(content)
    content = add_scan_button(content)
    content = add_cloud_buttons(content)
    content = improve_image_handling(content)
    index_path.write_text(content)
    print("\nUpdated index.html")
    update_assets()
    if commit_changes():
        print("\n" + "=" * 60)
        print("ALL FIXES APPLIED SUCCESSFULLY!")
        print("=" * 60)
        print("\nNext steps:")
        print("  1. Push to GitHub: git push origin main")
        print("  2. Wait for build to complete")
        print("  3. Download and install new APK")
    else:
        print("\nSome fixes applied but commit failed")

if __name__ == "__main__":
    main()
