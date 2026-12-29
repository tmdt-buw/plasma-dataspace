import { Component, EventEmitter, Output, ViewChild } from '@angular/core';
import { FormControl, FormGroup, Validators } from '@angular/forms';
import { CombinedModel, ModelingControllerService, ModelingInfo, SyntaxModel, SchemaAnalysisControllerService } from '@tmdt/smui';
import { v4 as uuidv4 } from 'uuid';
import { NzNotificationService } from 'ng-zorro-antd/notification';
import { Router} from '@angular/router';
import { appRoutesNames } from '../../app.routes.names';
import { DataProcessingControllerService, SampleDTO } from '../../dataprocessing/api/generated';
import { from, Subscription } from 'rxjs';
import { concatMap, finalize, map, switchMap, toArray } from 'rxjs/operators';
import { HttpClient } from '@angular/common/http';
import { NzUploadFile } from 'ng-zorro-antd/upload';
import { SchemaAnalysisComponent } from '../../schema-analysis/schema-analysis/schema-analysis.component';

@Component({
  selector: 'app-create-modeling',
  templateUrl: './create-modeling.component.html',
  styleUrls: ['./create-modeling.component.less'],
})
export class CreateModelingComponent {

  @ViewChild('schemaAnalysis')
  schemaAnalysisComponent: SchemaAnalysisComponent;

  dataId: string;
  modelId: string;
  syntaxModel: SyntaxModel;
  dpsAvailable = false;
  usingFiles = false;

  sampleData = '';
  sampleCounter = 0;

  files: NzUploadFile[] = [];
  submitting = false;
  private previews = 0;
  private sources = new Map<string, File>();

  // form
  form = new FormGroup({
    title: new FormControl('', [Validators.required, Validators.minLength(2), Validators.maxLength(255)]),
    description: new FormControl('', [Validators.required, Validators.maxLength(3500)])
  });
  error;
  success;

  @Output() modelingCreated = new EventEmitter();


  constructor(private modelingController: ModelingControllerService,
              private processingService: DataProcessingControllerService,
              private schemaAnalysisController: SchemaAnalysisControllerService,
              private notification: NzNotificationService,
              private router: Router,
              private http: HttpClient) {
    this.dataId = uuidv4();
    this.modelId = this.dataId;
    this.processingService.isAvailable().subscribe(() => this.dpsAvailable = true, () => console.log('DPS not available'));
  }


  onSubmit(): void {
    if (!this.isValid()) return;
    this.submitting = true;
    const sources = [...this.sources.values()];
    this.error = null;
    const combinedModel: CombinedModel = {id: this.modelId, syntaxModel: this.syntaxModel};
    this.modelingController.createNewModeling(combinedModel, null, false,
      this.form.get('title').value, this.form.get('description').value, this.dataId)
      .subscribe((res: ModelingInfo) => {
        if (!res?.id) {
          this.error = new Error('Modeling service returned no model identifier');
          this.submitting = false;
          return;
        }
        // Persist source versions only after the model referencing them exists.
        const finish = () => {
          this.form.reset();
          this.sources.clear();
          this.router.navigate([appRoutesNames.MODELS + '/' + res.id]);
        };
        from(sources).pipe(
          concatMap(file => this.processingService.uploadFile(file, this.dataId)),
          toArray()
        ).subscribe(finish, () => {
          this.notification.error('Model created, upload incomplete',
            'Check the conversion dialog and upload any missing source files there.');
          finish();
        });
      }, error => {
        this.submitting = false;
        this.error = error;
      });
  }

  isValid(): boolean {
    return !this.submitting && !this.previews && this.form.valid && !!this.syntaxModel;
  }

  removeFile = (file: NzUploadFile): boolean => {
    if (this.submitting) return false;
    this.sources.delete(file.uid);
    this.usingFiles = this.sources.size > 0;
    return true;
  };

  onSchemaAvailable(schema: SyntaxModel): void {
    this.syntaxModel = schema;
  }

  onSchemaAnalysisError(errorMessage: string): void {
    this.syntaxModel = undefined;
  }

  uploadFile = (item): Subscription => {
    const file = item.file;
    const body = new FormData();
    body.append('file', file);
    const {basePath, withCredentials} = this.processingService.configuration;
    this.previews++;
    return this.http.post<SampleDTO>(basePath + '/api/dps/files/preview', body, {
      params: {dataId: this.dataId}, withCredentials
    }).pipe(
      switchMap(response => this.schemaAnalysisController.initAnalysis(this.dataId).pipe(map(() => response))),
      finalize(() => this.previews--)
    ).subscribe(response => {
      for (const sample of response.samples || []) {
        if (this.sampleCounter >= 10) break;
        this.schemaAnalysisComponent.addSample(JSON.parse(sample));
        this.sampleCounter++;
      }
      this.sources.set(file.uid, file);
      this.usingFiles = true;
      item.onSuccess(response, file);
    }, error => {
      this.notification.error('Could not preview file', error?.error?.message || error.message);
      item.onError(error);
    });
  };
}
